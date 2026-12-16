package ru.rainedev.raine.telegram;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.tdlight.jni.TdApi;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Tracks server confirmation, never equating local TDLib acceptance with sending. */
public final class TelegramDelivery {
    private static final Logger log = LoggerFactory.getLogger(TelegramDelivery.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
    private static final long RETENTION_MS = Duration.ofHours(6).toMillis();
    public enum Status { PENDING, CONFIRMED, FAILED, UNKNOWN }
    public record MessageKey(long chatId, long messageId) {}
    public record Entry(String id, String kind, long chatId, String fingerprint, long at,
                        Status status, List<MessageKey> messages,
                        @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean partialFailure,
                        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<MessageKey> delivered) {
        public Entry {
            // Старый журнал не имел отдельного списка уже подтверждённых частей.
            delivered = delivered == null ? List.of() : List.copyOf(delivered);
        }

        public Entry(String id, String kind, long chatId, String fingerprint, long at,
                     Status status, List<MessageKey> messages) {
            this(id, kind, chatId, fingerprint, at, status, messages, false, List.of());
        }

        Entry progress(List<MessageKey> waiting, boolean failed, List<MessageKey> confirmed) {
            return new Entry(id, kind, chatId, fingerprint, at, status, waiting, failed, confirmed);
        }
    }

    /** Expected refusal, not a model-quality rejection and never a reason to resend. */
    public static final class Unavailable extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        /**
         * true — исход известен (отправка точно не началась или точно
         * провалилась). false — UNKNOWN/PENDING: TDLib мог ещё выгружать файл,
         * и временный файл удалять нельзя.
         */
        private final boolean definitive;

        public Unavailable(String message) { this(message, false); }

        public Unavailable(String message, boolean definitive) {
            super(message);
            this.definitive = definitive;
        }

        public boolean definitive() {
            return definitive;
        }
    }

    private final Path file;
    private final Clock clock;
    private final Duration timeout;
    private final Duration settling;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    // Пустой результат означает замену временного id без доступного
    // объекта Message. Реальный отказ завершает future исключением.
    private final Map<MessageKey, CompletableFuture<Optional<TdApi.Message>>> confirmations = new LinkedHashMap<>();
    private final Map<MessageKey, CompletableFuture<TdApi.Story>> stories = new LinkedHashMap<>();
    /**
     * Ожидаемый generation текущего хода. Наследуемый нарочно: вложенные
     * задачи хода (фото, распознавание) выполняются на своих потоках и должны
     * нести тот же guard, иначе могли бы отправить после отмены хода.
     */
    private final InheritableThreadLocal<Long> expectedGeneration = new InheritableThreadLocal<>();
    private static final class DefinitiveFailure extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        DefinitiveFailure(String message) { super(message); }
    }

    private static final class ConfirmedWithoutId extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        ConfirmedWithoutId() { super("Temporary id replaced; refresh the chat for the final message id"); }
    }

    public void bindGeneration(long generation) { expectedGeneration.set(generation); }
    public void clearGeneration() { expectedGeneration.remove(); }
    private final ConcurrentLinkedQueue<TdApi.Message> confirmedMessages = new ConcurrentLinkedQueue<>();
    private boolean connected;
    private boolean storageFailed;
    /** Журнал не прочитался при старте: пробная запись стёрла бы его содержимое. */
    private boolean journalUnreadable;
    private long readyAt;
    private long generation;

    /** Момент, когда связь пропала. Ноль — значит онлайн. */
    private long offlineSince;
    /** Когда связь вернулась. Нужна, чтобы показать ей, сколько она была оффлайн. */
    private long lastOfflineStart;
    private long lastOfflineEnd;

    public TelegramDelivery(Path file) {
        // 5 секунд было мало даже для текста на медленной связи, а для медиа
        // (загрузка фото/видео/голосового в TDLib) — заведомо мало: аплоад на
        // плохом канале спокойно занимает десятки секунд. Превышение окна не
        // означает провал: запись помечалась UNKNOWN, generation инкрементился
        // и ready() блокировал ВСЕ исходящие до сверки, хотя сообщение обычно
        // просто доходило. Окно ожидания подтверждения одно — для всех типов.
        this(file, Clock.systemUTC(), Duration.ofSeconds(60), Duration.ofSeconds(3));
    }

    TelegramDelivery(Path file, Clock clock, Duration timeout, Duration settling) {
        this.file = file;
        this.clock = clock;
        this.timeout = timeout;
        this.settling = settling;
        loadJournal();
    }

    /**
     * Читает журнал (или перечитывает после временного сбоя). Вызывается из
     * конструктора и из {@link #requireReady()}: файл мог быть недоступен
     * мгновение (EIO, занят редактором), и без повторного чтения процесс
     * оставался бы с навсегда выключенными исходящими.
     */
    private void loadJournal() {
        if (file == null) {
            storageFailed = false;
            journalUnreadable = false;
            return;
        }
        if (Files.notExists(file)) {
            entries.clear();
            storageFailed = false;
            journalUnreadable = false;
            return;
        }
        try {
            // Пустой файл — это не порча: журнал мог быть создан и оборван
            // до первой записи. Иначе он навсегда блокировал бы отправку.
            if (Files.size(file) == 0) {
                entries.clear();
                storageFailed = false;
                journalUnreadable = false;
                return;
            }
        } catch (java.io.IOException e) {
            // размер не прочитался — ниже обычное чтение даст точную ошибку
        }
        entries.clear();
        try {
            Entry[] saved = JSON.readValue(file.toFile(), Entry[].class);
            // Валидный JSON ещё не гарантирует целый журнал. Проверяем весь
            // набор до привязки ожиданий: иначе сверка первой записи может
            // затереть повреждённый хвост файла.
            var seen = new java.util.HashSet<String>();
            for (Entry e : saved) {
                if (e == null || e.id() == null || e.id().isBlank() || !seen.add(e.id())
                        || e.kind() == null || e.kind().isBlank() || e.status() == null
                        || e.fingerprint() == null || e.fingerprint().isBlank()
                        || e.messages() == null || e.messages().stream().anyMatch(java.util.Objects::isNull)) {
                    throw new IllegalStateException("Incomplete or duplicate Telegram delivery entry");
                }
            }
            for (Entry e : saved) {
                if (!unresolved(e)) {
                    entries.put(e.id(), e);
                } else if (e.status() == Status.PENDING && e.messages().isEmpty()) {
                    // PENDING без единого ключа: write-ahead записал намерение,
                    // но подтверждения не было. Держать это UNKNOWN значило бы
                    // блокировать ВСЕ исходящие навсегда после падения в этом
                    // окне — помечаем FAILED, чтобы дать путь восстановления.
                    // UNKNOWN без ключей (отправка началась) остаётся блокирующим
                    entries.put(e.id(), copy(e, Status.FAILED, e.messages()));
                    log.warn("Журнал доставки: незавершённая запись {} помечена FAILED", e.id());
                } else {
                    entries.put(e.id(), copy(e, Status.UNKNOWN, e.messages()));
                }
            }
            storageFailed = false;
            journalUnreadable = false;
            // Bind saved temporary IDs before TDLib starts delivering updates.
            for (Entry e : List.copyOf(entries.values())) {
                if (unresolved(e) && !e.messages().isEmpty()) {
                    List<? extends CompletableFuture<?>> waits = e.kind().equals("PostStory")
                            ? e.messages().stream().map(key -> trackStory(e, key)).toList()
                            : e.messages().stream().map(key -> trackMessage(e, key)).toList();
                    CompletableFuture.allOf(waits.toArray(CompletableFuture[]::new))
                            .whenComplete((ignored, error) -> finish(e.id(), error));
                }
            }
        } catch (Exception e) {
            storageFailed = true;
            // журнал не прочитан — перезаписывать его пробой нельзя:
            // это стёрло бы невосстановленные записи о прошлых отправках
            journalUnreadable = true;
            log.error("Telegram delivery journal cannot be read; outgoing actions are paused", e);
        }
    }

    public synchronized void connection(boolean ready) {
        if (connected == ready) return;
        connected = ready;
        readyAt = clock.millis();
        generation++;
        if (ready) {
            // связь вернулась: запоминаем, сколько её не было, — это она
            // должна знать, чтобы не придумывать себе разговоров за это время
            if (offlineSince > 0) {
                lastOfflineStart = offlineSince;
                lastOfflineEnd = clock.millis();
                offlineSince = 0;
            }
        } else if (offlineSince == 0) {
            offlineSince = clock.millis();
        }
        log.info("Telegram transport {} (generation {})", ready ? "synchronizing" : "offline", generation);
    }

    /** Есть ли связь прямо сейчас, без учёта неподтверждённых действий. */
    public synchronized boolean online() {
        return connected;
    }

    /**
     * Сколько времени не было связи и когда она вернулась. Нужно ей самой:
     * человек, у которого полдня не работал мессенджер, помнит об этом и не
     * выдумывает, что кому-то отвечал.
     *
     * @return пустая строка, если обрывов не было
     */
    public synchronized String outageSummary() {
        // пока обрыв продолжается, длительность неизвестна — не пугаем раньше
        // времени; статус и так говорит «NOT reachable». После возврата связи
        // рассказываем, сколько её не было и что в это время ничего не ушло.
        if (offlineSince > 0 || lastOfflineStart <= 0) return "";
        // Старый обрыв не должен вечно висеть в каждом промпте: через полдня
        // это уже не «сейчас», а шум, на который модель будет ссылаться.
        if (clock.millis() - lastOfflineEnd > java.time.Duration.ofHours(12).toMillis()) {
            lastOfflineStart = 0;
            lastOfflineEnd = 0;
            return "";
        }
        long minutes = Math.max(1, (lastOfflineEnd - lastOfflineStart) / 60_000);
        return "Telegram was unreachable from " + localTime(lastOfflineStart) + " to "
                + localTime(lastOfflineEnd) + " (about " + minutes + " min). "
                + "Nothing was sent during that time, so it could not have talked to anyone. "
                + "The connection was unavailable locally; consult delivery confirmations for individual actions.";
    }

    /** Забыть про последний обрыв: после ночного пересмотра он уже не важен. */
    public synchronized void forgetOutage() {
        lastOfflineStart = 0;
        lastOfflineEnd = 0;
    }

    private String localTime(long millis) {
        return java.time.Instant.ofEpochMilli(millis)
                .atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
    }

    public synchronized long generation() { return generation; }
    public synchronized boolean connected() { return connected; }
    public synchronized boolean ready() {
        return connected && clock.millis() - readyAt >= settling.toMillis()
                && !storageFailed && entries.values().stream().noneMatch(TelegramDelivery::unresolved);
    }

    public synchronized void requireReady() {
        Long expected = expectedGeneration.get();
        if (expected != null && expected != generation) {
            throw new Unavailable("Not submitted: this intention predates a Telegram interruption. "
                    + "Reopen the chat after synchronization before choosing any new action.", true);
        }
        retryJournal();
        if (journalUnreadable) {
            throw new Unavailable("Telegram delivery journal cannot be read; outgoing actions are paused. "
                    + "Check disk access and the journal file, then retry.", true);
        }
        if (!ready()) throw new Unavailable("Telegram is offline, synchronizing, or an earlier action is unconfirmed. "
                + "No new action was submitted. Wait; do not send substitutes or repeat earlier actions.", true);
    }

    /** Из фоновой сверки тоже: при отказе диска ready() скрывает инструменты
     *  отправки, и до requireReady() обычный ход может больше не дойти. */
    public synchronized void retryJournal() {
        if (!storageFailed) return;
        // Пробная запись поверх непрочитанного файла затёрла бы прошлые отправки.
        if (journalUnreadable) loadJournal();
        else probeStorage();
    }

    /** Пробная запись журнала: снимает storageFailed, если диск снова пишется. */
    private void probeStorage() {
        if (file == null) {
            storageFailed = false;
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            // тот же атомарный путь, что у остальной памяти: уникальный tmp,
            // fsync и запасной обычный move на ФС без ATOMIC_MOVE. Раньше
            // такая ФС навсегда останавливала все исходящие: ATOMIC_MOVE
            // бросал исключение, а пробная запись не могла его снять.
            ru.rainedev.raine.storage.AtomicFiles.writeString(file,
                    JSON.writeValueAsString(entries.values()));
            storageFailed = false;
            log.info("Telegram delivery journal is writable again; outgoing actions resumed");
        } catch (Exception ignored) {
            // диск всё ещё недоступен — исходящие остаются на паузе
        }
    }

    /** Supplier is called at most once, under the same lock as the connectivity check. */
    public <T extends TdApi.Object> T execute(TdApi.Function<T> request, Supplier<CompletableFuture<T>> send) {
        String id;
        CompletableFuture<T> submitted;
        synchronized (this) {
            requireReady();
            prune();
            String fingerprint = fingerprint(request);
            Entry duplicate = entries.values().stream()
                    .filter(e -> e.fingerprint().equals(fingerprint))
                    .filter(e -> unresolved(e) || clock.millis() - e.at() < duplicateWindow(request))
                    .findFirst().orElse(null);
            if (duplicate != null) throw new Unavailable("Not repeated: this action is already "
                    + duplicate.status() + "; operation_id=" + duplicate.id()
                    + ". Refresh the chat instead of rewording or resending it.", true);
            id = UUID.randomUUID().toString();
            entries.put(id, new Entry(id, request.getClass().getSimpleName(), chatId(request),
                    fingerprint, clock.millis(), Status.PENDING, List.of()));
            try {
                // Write ahead: a crash must not turn an uncertain submission into a retry.
                persist();
            } catch (RuntimeException error) {
                // Nothing was submitted. A phantom PENDING entry must not stay:
                // unresolved entries are never pruned, so it would block every
                // outgoing action even after the disk becomes writable again.
                entries.remove(id);
                throw error;
            }
            try {
                submitted = java.util.Objects.requireNonNull(send.get(), "No Telegram response future");
            } catch (RuntimeException error) {
                // Supplier упал до того, как future получен: запрос не ушёл
                // в TDLib вовсе. UNKNOWN здесь означал бы вечную блокировку
                // всех исходящих без единого id для сверки — это FAILED.
                entries.put(id, copy(entries.get(id), Status.FAILED, List.of()));
                generation++;
                persist();
                throw new Unavailable("Telegram submission failed before it was sent; operation_id=" + id
                        + ". Nothing was submitted; the action is marked FAILED.", true);
            }
        }
        int expected = switch (request) {
            case TdApi.ForwardMessages forward when forward.messageIds != null -> forward.messageIds.length;
            case TdApi.SendMessageAlbum album when album.inputMessageContents != null -> album.inputMessageContents.length;
            default -> -1;
        };
        long destination = chatId(request);
        CompletableFuture<T> completed = submitted.thenCompose(result -> confirmResult(id, result, destination, expected));
        // This dependent future includes journal bookkeeping before a successful caller returns.
        CompletableFuture<T> recorded = completed.whenComplete((result, error) -> finish(id, error));
        try {
            return recorded.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            return uncertain(id, false);
        } catch (InterruptedException e) {
            // Сначала фиксируем UNKNOWN на диске. Прерывание до persist()
            // закрыло бы FileChannel, оставив в журнале PENDING без id.
            try {
                return uncertain(id, true);
            } finally {
                Thread.currentThread().interrupt();
            }
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            ru.rainedev.raine.core.Fatal.check(cause instanceof RuntimeException r ? r : new IllegalStateException(cause));
            Status status;
            synchronized (this) {
                Entry entry = entries.get(id);
                // запись могла уйти в prune (журнал переполнился на другом
                // потоке): NPE здесь пробил бы контракт «всегда Unavailable»
                if (entry == null) {
                    throw new Unavailable("Telegram action outcome lost from the journal; operation_id=" + id
                            + ". Do not retry automatically; check current chat state. " + safeReason(cause));
                }
                status = entry.status();
            }
            throw new Unavailable("Telegram action " + status + "; operation_id=" + id + ". "
                    + "Do not retry automatically; check current chat state. " + safeReason(cause),
                    // FAILED/CONFIRMED — исход известен; PENDING/UNKNOWN — нет
                    status != Status.PENDING && status != Status.UNKNOWN);
        }
    }

    private synchronized <T> T uncertain(String id, boolean interrupted) {
        Entry e = entries.get(id);
        // prune на другом потоке мог удалить решённую запись, пока мы ждали
        if (e == null) {
            log.warn("Telegram action: journal entry {} already pruned", id);
            throw new Unavailable("Telegram action outcome lost from the journal; operation_id=" + id
                    + (interrupted ? ". Waiting was interrupted." : ". Confirmation has not arrived within the wait limit.")
                    + " This is NOT proof it was sent or failed. It may still complete. Do not resend or follow up.");
        }
        // статус перечитывается после обновления записи: в сообщении должен
        // уйти итог (UNKNOWN/PENDING), а не то, что было до него
        Status status = e.status();
        if (status == Status.CONFIRMED) {
            // подтверждение пришло ровно на границе таймаута: действие уже
            // принято сервером, и «не дождались» никак не значит «не ушло»
            log.info("Telegram action CONFIRMED on the timeout boundary: operation_id={}, kind={}, chat={}",
                    id, e.kind(), e.chatId());
            throw new Unavailable("Telegram action CONFIRMED; operation_id=" + id
                    + ". The server accepted it; do not resend it.", true);
        }
        if (unresolved(e)) {
            status = e.messages().isEmpty() ? Status.UNKNOWN : Status.PENDING;
            entries.put(id, copy(e, status, e.messages()));
            generation++; // Invalidate the current model turn, even if connectivity never changed.
            persistInFlight();
        }
        log.warn("Telegram action {}: operation_id={}, kind={}, chat={}", status, id, e.kind(), e.chatId());
        boolean failed = status == Status.FAILED;
        throw new Unavailable("Telegram action " + status + "; operation_id=" + id
                + (failed
                    ? ". The action failed. Parts of a batch may still have arrived. Do not resend automatically."
                    : (interrupted ? ". Waiting was interrupted." : ". Confirmation has not arrived within the wait limit.")
                        + " This is NOT proof it was sent or failed. It may still complete. Do not resend or follow up."),
                failed);
    }

    private <T extends TdApi.Object> CompletableFuture<T> confirmResult(String id, T result,
                                                                       long destination, int expected) {
        if (result == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Empty Telegram response"));
        }
        if (result instanceof TdApi.Message message) {
            if (message.id == 0 || destination != 0 && message.chatId != destination) {
                // У запроса нет надёжного подтверждения. Не назначаем ему чужой id
                // и не снимаем блокировку повторной отправки.
                return CompletableFuture.failedFuture(new IllegalStateException("Invalid Telegram message confirmation"));
            }
            return awaitMessages(id, List.of(message), false).thenApply(messages -> {
                if (messages.isEmpty()) throw new ConfirmedWithoutId();
                @SuppressWarnings("unchecked") T confirmed = (T) messages.getFirst();
                return confirmed;
            });
        }
        if (result instanceof TdApi.Messages messages) {
            List<TdApi.Message> present = new ArrayList<>();
            // Бывает и укороченный ответ без null. Дубликат или сообщение
            // другого чата не подтверждает ещё один элемент запрошенного альбома.
            var seen = new java.util.HashSet<MessageKey>();
            if (messages.messages != null) {
                for (TdApi.Message message : messages.messages) {
                    if (message == null || message.id == 0 || destination != 0 && message.chatId != destination) continue;
                    if (seen.add(new MessageKey(message.chatId, message.id))) present.add(message);
                }
            }
            if (messages.messages == null || present.isEmpty() || present.size() != messages.messages.length
                    || expected >= 0 && present.size() != expected) {
                return awaitMessages(id, present, true).thenCompose(ignored ->
                        CompletableFuture.failedFuture(new DefinitiveFailure("Batch confirmation incomplete; do not repeat the batch")));
            }
            return awaitMessages(id, present, false).thenApply(confirmed -> {
                if (confirmed.size() != present.size()) throw new ConfirmedWithoutId();
                messages.messages = confirmed.toArray(TdApi.Message[]::new);
                return result;
            });
        }
        if (result instanceof TdApi.Story story && story.isBeingPosted) {
            synchronized (this) {
                MessageKey key = new MessageKey(story.posterChatId, story.id);
                Entry entry = entries.get(id);
                // запись могла исчезнуть из журнала (редкая гонка с prune):
                // copy(null, …) — NPE, а исход всё равно неизвестен
                if (entry == null) {
                    return CompletableFuture.failedFuture(
                            new Unavailable("Telegram action outcome lost from the journal; operation_id=" + id));
                }
                entries.put(id, copy(entry, entry.status(), List.of(key)));
                persistInFlight();
                return trackStory(entry, key).thenApply(confirmed -> {
                    @SuppressWarnings("unchecked") T value = (T) confirmed;
                    return value;
                });
            }
        }
        return CompletableFuture.completedFuture(result);
    }

    private synchronized CompletableFuture<List<TdApi.Message>> awaitMessages(String id, List<TdApi.Message> messages,
                                                                                 boolean incompleteBatch) {
        List<MessageKey> keys = messages.stream()
                .filter(m -> m.sendingState instanceof TdApi.MessageSendingStatePending)
                .map(m -> new MessageKey(m.chatId, m.id)).toList();
        Entry entry = entries.get(id);
        if (entry == null) {
            return CompletableFuture.failedFuture(
                    new Unavailable("Telegram action outcome lost from the journal; operation_id=" + id));
        }
        boolean failed = incompleteBatch || messages.stream()
                .anyMatch(m -> m.sendingState instanceof TdApi.MessageSendingStateFailed);
        var delivered = messages.stream().filter(m -> m.sendingState == null)
                .map(m -> new MessageKey(m.chatId, m.id)).toList();
        entries.put(id, entry.progress(keys, failed, delivered));
        if (!keys.isEmpty()) persistInFlight();
        List<CompletableFuture<Optional<TdApi.Message>>> waits = new ArrayList<>();
        for (TdApi.Message message : messages) {
            if (message.sendingState instanceof TdApi.MessageSendingStateFailed) {
                waits.add(CompletableFuture.failedFuture(new DefinitiveFailure("Message sending failed")));
            } else if (message.sendingState instanceof TdApi.MessageSendingStatePending) {
                waits.add(trackMessage(entry, new MessageKey(message.chatId, message.id)));
            } else {
                recordSent(entry, message);
                waits.add(CompletableFuture.completedFuture(Optional.of(message)));
            }
        }
        return CompletableFuture.allOf(waits.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> {
                    var confirmed = waits.stream().map(CompletableFuture::join).flatMap(Optional::stream).toList();
                    // Порядок альбома задаёт запрос, а не скорость загрузки каждого файла.
                    if (confirmed.size() > 1) {
                        var ordered = confirmed.stream().map(m -> new MessageKey(m.chatId, m.id)).toList();
                        synchronized (this) {
                            entries.computeIfPresent(id, (key, current) ->
                                    current.progress(current.messages(), current.partialFailure(), ordered));
                        }
                    }
                    return confirmed;
                });
    }

    /** Запрос уже ушёл. Сбой записи блокирует новые отправки, но ожидание ответа
     *  необходимо установить даже в этом случае. retryJournal запишет актуальный итог. */
    private void persistInFlight() {
        try {
            persist();
        } catch (Unavailable error) {
            log.warn("Не удалось записать промежуточный статус доставки: {}", error.getMessage());
        }
    }

    private CompletableFuture<Optional<TdApi.Message>> trackMessage(Entry entry, MessageKey key) {
        return confirmation(key).whenComplete((message, error) -> {
            TdApi.Message sent = message == null ? null : message.orElse(null);
            if (sent != null) recordSent(entry, sent);
            settled(entry.id(), key, sent == null ? null : new MessageKey(sent.chatId, sent.id), error);
        });
    }

    private CompletableFuture<TdApi.Story> trackStory(Entry entry, MessageKey key) {
        return storyConfirmation(key).whenComplete((story, error) -> settled(entry.id(), key,
                story == null ? null : new MessageKey(story.posterChatId, story.id), error));
    }

    /** Для незавершённой пачки сохраняем только оставшиеся ожидания и известные
     *  результаты. После рестарта отказ одной части не превращается в успех всей пачки. */
    private synchronized void settled(String id, MessageKey key, MessageKey confirmed, Throwable error) {
        Entry entry = entries.get(id);
        if (entry == null || !unresolved(entry) || !entry.messages().contains(key)) return;
        var waiting = new ArrayList<>(entry.messages());
        waiting.remove(key);
        var delivered = new ArrayList<>(entry.delivered());
        if (confirmed != null) delivered.add(confirmed);
        boolean failed = error != null && !(error instanceof ConfirmedWithoutId);
        entries.put(id, entry.progress(List.copyOf(waiting), entry.partialFailure() || failed, delivered));
        // Последнюю часть вместе с итогом атомарно запишет finish().
        if (!waiting.isEmpty()) persistInFlight();
    }

    private static boolean isTemporaryMessageId(long id) {
        // TDLib: yet-unsent id = server_id << 20 | local_id | type, с ненулевыми
        // младшими 20 битами. Знак тут ни при чём: временные id положительные.
        return (id & ((1L << 20) - 1)) != 0;
    }

    private static boolean isTemporaryStoryId(long id) {
        // StoryId.h: серверные истории 1..1_999_999_999, временные — больше
        return id > 1_999_999_999L;
    }

    private void recordSent(Entry entry, TdApi.Message message) {
        // альбом и пересылка — тоже «она ответила»: иначе ожидание ответа
        // висело бы после реально доставленных фото/сообщений
        if ((entry.kind().equals("SendMessage") || entry.kind().equals("SendMessageAlbum")
                || entry.kind().equals("ForwardMessages")) && message.schedulingState == null) {
            confirmedMessages.add(message);
        }
    }

    private synchronized CompletableFuture<Optional<TdApi.Message>> confirmation(MessageKey key) {
        return confirmations.computeIfAbsent(key, ignored -> new CompletableFuture<>());
    }

    public synchronized void succeeded(long oldId, TdApi.Message message) {
        MessageKey key = new MessageKey(message.chatId, oldId);
        // Keep early updates until SendMessage's response installs its waiter.
        confirmation(key).complete(Optional.of(message));
        trimEarlyUpdates();
    }

    public synchronized void failed(long chatId, long oldId, String reason) {
        confirmation(new MessageKey(chatId, oldId)).completeExceptionally(new DefinitiveFailure(reason));
        trimEarlyUpdates();
    }

    private void trimEarlyUpdates() {
        while (confirmations.size() > 512) {
            MessageKey oldest = confirmations.entrySet().stream().filter(e -> e.getValue().isDone())
                    .filter(e -> entries.values().stream().noneMatch(op -> unresolved(op) && op.messages().contains(e.getKey())))
                    .map(Map.Entry::getKey).findFirst().orElse(null);
            if (oldest == null) break;
            confirmations.remove(oldest);
        }
    }

    private synchronized CompletableFuture<TdApi.Story> storyConfirmation(MessageKey key) {
        return stories.computeIfAbsent(key, ignored -> new CompletableFuture<>());
    }

    public synchronized void storySucceeded(int oldId, TdApi.Story story) {
        storyConfirmation(new MessageKey(story.posterChatId, oldId)).complete(story);
        trimStoryUpdates();
    }

    public synchronized void storyFailed(long chatId, int oldId, String reason) {
        storyConfirmation(new MessageKey(chatId, oldId)).completeExceptionally(new DefinitiveFailure(reason));
        trimStoryUpdates();
    }

    private void trimStoryUpdates() {
        while (stories.size() > 256) {
            MessageKey oldest = stories.entrySet().stream().filter(e -> e.getValue().isDone())
                    .map(Map.Entry::getKey).findFirst().orElse(null);
            if (oldest == null) break;
            stories.remove(oldest);
        }
    }

    private synchronized void finish(String id, Throwable error) {
        Entry e = entries.get(id);
        if (e == null || !unresolved(e)) return;
        Throwable root = error;
        while (root instanceof java.util.concurrent.CompletionException && root.getCause() != null) root = root.getCause();
        boolean rejected = root instanceof DefinitiveFailure
                || root instanceof it.tdlight.client.TelegramError api && api.getErrorCode() > 0 && api.getErrorCode() < 500;
        Status status = root == null || root instanceof ConfirmedWithoutId
                ? Status.CONFIRMED : rejected ? Status.FAILED : Status.UNKNOWN;
        if (status == Status.CONFIRMED && e.partialFailure()) status = Status.FAILED;
        if (status == Status.UNKNOWN) generation++;
        entries.put(id, copy(e, status, status == Status.UNKNOWN ? e.messages() : e.delivered()));
        persist();
        log.info("Telegram action {}: operation_id={}, kind={}, chat={}", status, id, e.kind(), e.chatId());
    }

    /** Retry reads only, never submissions. Unknown IDs remain blocked for operator reconciliation. */
    public void reconcile(java.util.function.Function<MessageKey, CompletableFuture<TdApi.Message>> lookup,
                          java.util.function.Function<MessageKey, CompletableFuture<TdApi.Story>> storyLookup) {
        List<MessageKey> pending;
        List<MessageKey> pendingStories;
        synchronized (this) {
            pending = entries.values().stream().filter(TelegramDelivery::unresolved)
                    .filter(e -> !e.kind().equals("PostStory"))
                    .flatMap(e -> e.messages().stream()).distinct().toList();
            pendingStories = entries.values().stream().filter(TelegramDelivery::unresolved)
                    .filter(e -> e.kind().equals("PostStory"))
                    .flatMap(e -> e.messages().stream()).distinct().toList();
        }
        // Сетевой запрос и ожидание throttle не должны задерживать обновления TDLib.
        for (MessageKey key : pendingStories) {
            readForReconciliation(storyLookup, key).thenAccept(story -> {
                if (story.posterChatId == key.chatId() && !story.isBeingPosted) {
                    storySucceeded((int) key.messageId(), story);
                }
            }).exceptionally(error -> {
                if (isDefinitiveMiss(error)) {
                    // Временный id истории TDLib заменяет настоящим, и после
                    // рестарта GetStory по старому id законно отвечает 404.
                    // Это не провал: история ушла, как и с временным id
                    // сообщения (ниже). Считать её FAILED — соврать модели и
                    // спровоцировать повторную публикацию.
                    if (isTemporaryStoryId(key.messageId())) {
                        log.info("Reconcile: story chat={}, temporary_id={} already replaced by the server "
                                + "— marking confirmed", key.chatId(), key.messageId());
                        markStoryConfirmed(key);
                    } else {
                        log.warn("Reconcile: story {} is gone server-side; marking failed", key.messageId());
                        storyFailed(key.chatId(), (int) key.messageId(), "story not found during reconcile");
                    }
                } else {
                    log.warn("Cannot reconcile story chat={}, id={}; outcome remains unconfirmed",
                            key.chatId(), key.messageId());
                }
                return null;
            });
        }
        for (MessageKey key : pending) {
            readForReconciliation(lookup, key).thenAccept(message -> {
                if (message.chatId != key.chatId()) return;
                if (message.sendingState == null) succeeded(key.messageId(), message);
                else if (message.sendingState instanceof TdApi.MessageSendingStateFailed)
                    failed(key.chatId(), key.messageId(), "TDLib reports sending failed");
            }).exceptionally(error -> {
                // Удалённое/протухшее сообщение — окончательный ответ, но не
                // для ВРЕМЕННОГО id: если отправка удалась, TDLib заменил его
                // серверным, и GetMessage на старый id законно отвечает 404.
                // Считать это провалом — значит соврать модели и спровоцировать
                // повторную отправку уже доставленного сообщения.
                if (isDefinitiveMiss(error) && isTemporaryMessageId(key.messageId())) {
                    log.info("Reconcile: temporary message chat={} id={} already replaced by the server "
                            + "— marking confirmed", key.chatId(), key.messageId());
                    markConfirmed(key);
                } else if (isDefinitiveMiss(error)) {
                    log.warn("Reconcile: message chat={} id={} is gone server-side; marking failed",
                            key.chatId(), key.messageId());
                    failed(key.chatId(), key.messageId(), "message not found during reconcile");
                } else {
                    log.warn("Cannot reconcile Telegram message chat={}, temporary_id={}; outcome remains unconfirmed",
                            key.chatId(), key.messageId());
                }
                return null;
            });
        }
    }

    private static <T> CompletableFuture<T> readForReconciliation(
            java.util.function.Function<MessageKey, CompletableFuture<T>> lookup, MessageKey key) {
        try {
            return java.util.Objects.requireNonNull(lookup.apply(key));
        } catch (RuntimeException failure) {
            // Отказ на одном id (в том числе до создания future) не отменяет сверку остальных.
            return CompletableFuture.failedFuture(failure);
        }
    }

    public List<TdApi.Message> drainConfirmed() {
        List<TdApi.Message> result = new ArrayList<>();
        TdApi.Message message;
        while ((message = confirmedMessages.poll()) != null) result.add(message);
        return result;
    }

    /**
     * Временный id исчез после рестарта: сервер заменил его настоящим, значит
     * сообщение ушло. Отдельного TdApi.Message у нас уже нет, но запись в
     * журнале обязана перестать быть нерешённой — иначе ready() навсегда
     * блокирует все исходящие.
     */
    private synchronized void markConfirmed(MessageKey key) {
        // Исход всей пачки определяет allOf. Если прервать одно ожидание
        // исключением, поздний успех остальных превращался в FAILED.
        var wait = confirmations.get(key);
        if (wait != null) wait.complete(Optional.empty());
        trimEarlyUpdates();
    }

    /** История: временный id заменён серверным, значит публикация состоялась. */
    private synchronized void markStoryConfirmed(MessageKey key) {
        // Объект истории не вернулся. Завершаем обычную цепочку, не выдавая
        // заменённый временный id за окончательный и не возвращая null вызывающему.
        var wait = stories.remove(key);
        if (wait != null) wait.completeExceptionally(new ConfirmedWithoutId());
    }

    public synchronized String statusPrompt() {
        StringBuilder text = new StringBuilder();
        String outage = outageSummary();
        if (!outage.isBlank()) {
            text.append("[Telegram outage] ").append(outage).append('\n');
        }
        if (!ready()) {
            text.append("[Telegram outage] Telegram is NOT reachable right now. Nothing can be sent. "
                    + "Actions refused before submission did not happen. Earlier unconfirmed actions may still "
                    + "complete. Do not write in your diary that you "
                    + "talked to anyone while offline. Think, take photos, write about the day itself. "
                    + "When the connection comes back you will see fresh messages and can answer them then.\n");
        }
        text.append("[Telegram delivery facts] Only CONFIRMED means accepted by the server, "
                + "not read by the recipient. PENDING/UNKNOWN actions must not be repeated or treated as completed.\n");
        var recent = new ArrayList<>(entries.values());
        for (Entry e : recent.subList(Math.max(0, recent.size() - 20), recent.size())) {
            text.append(e.id()).append(' ').append(e.kind()).append(" chat=").append(e.chatId())
                    .append(' ').append(e.status()).append(" message_ids=").append(e.messages());
            if (!e.delivered().isEmpty()) text.append(" confirmed_parts=").append(e.delivered());
            if (e.status() == Status.FAILED && !e.messages().isEmpty()) {
                text.append(" (partial delivery, do not repeat the batch)");
            }
            text.append('\n');
        }
        return text.toString();
    }

    /**
     * Сколько отправок ещё не подтверждено. Периодическая сверка нужна именно
     * по этому числу: при живом соединении {@link #ready()} остаётся false,
     * пока запись PENDING/UNKNOWN не разрешится, а сам по себе reconcile
     * срабатывает только на старте и на переподключении. Ответ, потерянный
     * посреди стабильной связи, иначе блокировал бы все исходящие до рестарта.
     */
    public synchronized int unresolvedCount() {
        return (int) entries.values().stream().filter(TelegramDelivery::unresolved).count();
    }

    /** Краткий статус для терминальной панели: связь и хвост журнала доставки. */
    public synchronized String statusSummary() {
        long unresolved = entries.values().stream().filter(TelegramDelivery::unresolved).count();
        long confirmed = entries.values().stream().filter(e -> e.status() == Status.CONFIRMED).count();
        return (connected ? "связь есть" : "нет связи")
                + " · подтверждено: " + confirmed
                + " · не решено: " + unresolved
                + (storageFailed ? " · ЖУРНАЛ НЕ ПИШЕТСЯ" : "");
    }

    private void prune() {
        entries.values().removeIf(e -> !unresolved(e) && clock.millis() - e.at() > RETENTION_MS);
        // Bound terminal history, but never silently forget an uncertain operation.
        while (entries.size() > 256) {
            String oldest = entries.values().stream().filter(e -> !unresolved(e)).map(Entry::id).findFirst().orElse(null);
            if (oldest == null) break;
            entries.remove(oldest);
        }
    }

    private static boolean unresolved(Entry e) { return e.status() == Status.PENDING || e.status() == Status.UNKNOWN; }
    private static Entry copy(Entry e, Status status, List<MessageKey> keys) {
        if (status == Status.UNKNOWN || status == Status.PENDING) {
            return new Entry(e.id(), e.kind(), e.chatId(), e.fingerprint(), e.at(), status, keys,
                    e.partialFailure(), e.delivered());
        }
        return new Entry(e.id(), e.kind(), e.chatId(), e.fingerprint(), e.at(), status, keys);
    }

    private void persist() {
        if (file == null) return;
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            // Атомарная запись с fsync и запасным путём: ATOMIC_MOVE сам по
            // себе не поддержан на части ФС, и исключение из move навсегда
            // останавливало исходящие даже при живом диске.
            ru.rainedev.raine.storage.AtomicFiles.writeString(file,
                    JSON.writeValueAsString(entries.values()));
            // диск мог вернуться: предыдущий сбой записи не должен останавливать
            // исходящие навсегда, раз журнал снова пишется
            if (storageFailed) {
                storageFailed = false;
                log.info("Telegram delivery journal is writable again; outgoing actions resumed");
            }
        } catch (Exception error) {
            storageFailed = true;
            throw new Unavailable("Delivery journal cannot be saved; outgoing actions paused. Check disk access.", true);
        }
    }

    /** Окончательный «не найдено» — только 404 или 400 с текстом not found.
     *  429/420 и прочие 4xx временные: считать их окончательными значило бы
     *  помечать недоставленное CONFIRMED (или доставленное FAILED). */
    private static boolean isDefinitiveMiss(Throwable error) {
        Throwable root = error;
        while (root instanceof java.util.concurrent.CompletionException && root.getCause() != null) {
            root = root.getCause();
        }
        if (!(root instanceof it.tdlight.client.TelegramError api)) {
            return false;
        }
        if (api.getErrorCode() == 404) {
            return true;
        }
        return api.getErrorCode() == 400
                && String.valueOf(api.getErrorMessage()).toLowerCase(java.util.Locale.ROOT)
                        .contains("not found");
    }

    private static String safeReason(Throwable error) {
        return error == null ? "" : String.valueOf(error.getMessage());
    }

    private static long chatId(TdApi.Function<?> request) {
        try { return request.getClass().getField("chatId").getLong(request); }
        catch (ReflectiveOperationException ignored) { return 0; }
    }

    private static long duplicateWindow(TdApi.Function<?> request) {
        // SetPollAnswer replaces the selection and is idempotent. In particular A → B → A is valid.
        // Unknown or pending submissions still block further writes via requireReady().
        if (request instanceof TdApi.SetPollAnswer) return 0;
        // Одно 10-минутное окно для всех типов, включая медиа без текста:
        // отправить один и тот же стикер дважды за день — обычное дело,
        // а 6-часовое окно превращало это в «Not repeated». Повторы
        // нерешённых (PENDING/UNKNOWN) действий по-прежнему блокируются
        // бессрочно — их отсеивает ветка unresolved() выше.
        return Duration.ofMinutes(10).toMillis();
    }

    private static String fingerprint(TdApi.Function<?> request) {
        try {
            Object identity = request;
            if (request instanceof TdApi.SendMessage send) {
                Object content = switch (send.inputMessageContent) {
                    case TdApi.InputMessagePhoto p -> p.photo == null ? null : p.photo.photo;
                    case TdApi.InputMessageVideo v -> v.video == null ? null : v.video.video;
                    case TdApi.InputMessageVoiceNote v -> v.voiceNote;
                    case TdApi.InputMessageSticker s -> s.sticker;
                    default -> send.inputMessageContent;
                };
                // одинаковый текст в тот же чат — тот же отпечаток, даже если
                // второй вызов шёл reply-ю на другое сообщение или в другой
                // топик: для читателя это одно и то же «сказал два раза».
                // Отложка остаётся отдельным отпечатком — это другое сообщение
                // Arrays.asList, а не List.of: содержимое может быть null
                // (фото без объекта), и List.of на этом падал NPE — запрос
                // отвергался как «нельзя опознать», хотя опознать его можно
                var key = new ArrayList<>(java.util.Arrays.asList("SendMessage", send.chatId, content));
                if (send.options != null && send.options.schedulingState != null) key.add(send.options.schedulingState);
                identity = key;
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(identity)));
        } catch (Exception error) {
            throw new Unavailable("Cannot identify this Telegram action safely; it was not submitted.", true);
        }
    }
}
