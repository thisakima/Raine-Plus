package ru.rainedev.raine.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import ru.rainedev.raine.llm.Message;

/** Bounded, day-scoped activity context, separate from the diary transcript.
 *  <p>
 *  Ключевые действия (открыла сайт, куда обещала зайти; сделала фото; записала
 *  дневник) живут отдельным «маяком»: они не вымываются потоком мелких
 *  событий, как обычные записи. Без этого она честно заходила в ВК днём,
 *  а вечером писала «так и не дошла» — короткая память уже была затёрта.
 *  <p>
 *  Хранилище {@code data/recent_activity.txt} держит факты за сегодня и
 *  переживает перезапуск. При смене дня вчерашний файл переносится в
 *  {@code recent_activity-YYYY-MM-DD.txt} рядом с дневником: память
 *  затухает со временем, как у человека, но день не исчезает в полночь.
 *  Читает архив {@link #yesterdayFacts()}: свежий вчерашний день ещё
 *  подмешивается в контекст — «вчера я писала ему в ВК» остаётся в руках.
 */
final class RecentActivity {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RecentActivity.class);
    private static final int MAX_ENTRIES = 16;
    private static final int MAX_ENTRY_CHARS = 800;
    private static final int MAX_PROMPT_CHARS = 4800;
    /** Ключевые действия держатся дольше мелких: другой лимит, другая очередь.
     *  Файл переживает рестарт — лимит расширен до целого дня средней жизни. */
    private static final int MAX_KEY_EVENTS = 60;
    private final ArrayDeque<String> entries = new ArrayDeque<>();
    private final ArrayDeque<String> keyEvents = new ArrayDeque<>();
    private final Path store;
    private final java.time.Clock clock;
    private LocalDate day;

    RecentActivity(Path store) {
        this(store, java.time.Clock.systemDefaultZone());
    }

    RecentActivity(Path store, java.time.Clock clock) {
        this.store = store;
        this.clock = clock;
        this.day = LocalDate.now(clock);
        if (store != null) loadToday();
    }

    // После полуночи первый запрос к памяти может опередить первую запись.
    private void refreshDay() {
        LocalDate today = LocalDate.now(clock);
        if (today.equals(day)) return;
        entries.clear();
        keyEvents.clear();
        day = today;
        if (store != null) loadToday();
    }

    /** Читает ключевые факты сегодняшнего дня; вчерашний файл уходит в архив. */
    private void loadToday() {
        if (!Files.isRegularFile(store)) return;
        try {
            List<String> lines = Files.readAllLines(store, StandardCharsets.UTF_8);
            if (lines.isEmpty()) return;
            String header = lines.get(0).strip();
            if (!header.startsWith("day ")) return;
            LocalDate fileDay = parseDay(header.substring(4));
            if (fileDay == null) return;
            if (!fileDay.equals(day)) {
                archive(lines, fileDay);
                return;
            }
            for (String line : lines.subList(1, lines.size())) {
                line = line.strip();
                if (line.isEmpty()) continue;
                // в файле время нужно для архивов и Habits, а в памяти и в
                // промпте факт живёт без него, чтобы можно было найти действие по имени
                line = line.replaceFirst("^\\d{1,2}:\\d{2} ", "");
                if (line.isEmpty()) continue;
                if (keyEvents.size() == MAX_KEY_EVENTS) keyEvents.removeFirst();
                keyEvents.addLast(line);
            }
        } catch (IOException e) {
            // Файл дня — удобство, а не условие жизни: права, битая кодировка
            // или занятый файл не должны мешать боту запуститься. Раньше
            // исключение отсюда доходило до старта приложения и валило его.
            log.warn("Факты дня не прочитались, начинаю с пустых: {}", e.getMessage());
        }
    }

    /** «day 2026-12-02» → LocalDate; null, если дата не разобралась. */
    private static LocalDate parseDay(String raw) {
        try {
            return LocalDate.parse(raw.strip());
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /** Вчерашний файл — не в мусор, а в архив рядом с дневником.
     *  @return true, если архив на диске есть (свой или прежний) — тогда
     *  текущий файл можно начинать заново, не теряя вчерашний день */
    private boolean archive(List<String> lines, LocalDate fileDay) {
        try {
            Path archiveFile = store.resolveSibling(
                    "recent_activity-" + fileDay + ".txt");
            if (!Files.exists(archiveFile)) {
                // ДВА писателя — tmp + атомарный move, а не прямая запись:
                // краш посередине Files.write оставлял обрезанный архив, а
                // exists() на следующем старте принимал его за полный и
                // persist() безжалостно резал текущий файл — вторая половина
                // дня терялась навсегда
                Path tmp = archiveFile.resolveSibling(
                        archiveFile.getFileName() + ".tmp-" + java.util.UUID.randomUUID());
                    try {
                        Files.write(tmp, lines, StandardCharsets.UTF_8);
                        try {
                            Files.move(tmp, archiveFile, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                        } catch (java.nio.file.FileAlreadyExistsException already) {
                            // другой поток успел раньше — его версия и есть архив
                        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                            // ФС без ATOMIC_MOVE (сетевые/чужие): обычный move в
                            // том же каталоге. Без этого смена дня не наступала
                            // бы вовсе — persist навсегда пропускал бы запись.
                            Files.move(tmp, archiveFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        }
                    } finally {
                    try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
                }
            }
            return Files.isRegularFile(archiveFile);
        } catch (IOException e) {
            // архив не критичен для хода, но вчерашний день терять молча нельзя:
            // persist оставит старый файл, если архив не записался
            log.warn("Вчерашний день не заархивировался: {}", e.getMessage());
            return false;
        }
    }

    /** Факты вчерашнего дня — свежие, «вчера она писала в ВК» ещё при ней. */
    synchronized String yesterdayFacts() {
        refreshDay();
        if (store == null) return "";
        LocalDate yesterday = LocalDate.now(clock).minusDays(1);
        Path archiveFile = store.resolveSibling("recent_activity-" + yesterday + ".txt");
        if (!Files.isRegularFile(archiveFile)) return "";
        try {
            List<String> lines = Files.readAllLines(archiveFile, StandardCharsets.UTF_8);
            if (lines.size() <= 1) return "";
            // вчерашний день — уже «далеко»: только важное, без деталей страницы
            var picked = new ArrayDeque<String>();
            int budget = 1200;
            // индекс 0 — служебный заголовок "day …": в факты он не должен
            // попасть, когда записей мало и скан добирается до него
            for (var it = lines.listIterator(lines.size());
                 it.hasPrevious() && it.previousIndex() > 0 && budget > 2; ) {
                String line = it.previous().strip();
                if (line.isEmpty()) continue;
                if (line.length() + 2 > budget) break;
                picked.addFirst(line);
                budget -= line.length() + 2;
            }
            if (picked.isEmpty()) return "";
            return "What you actually did yesterday (facts to stay consistent with):\n- "
                    + String.join("\n- ", picked);
        } catch (IOException e) {
            return "";
        }
    }

    /** Аппендит факт в файл дня; неудача не должна рушить момент жизни.
     *  Смена дня на ходу: вчерашнее — в архив, новый день — с чистого листа. */
    private void persist(String entry) {
        if (store == null) return; // без хранилища: только память процесса
        // время — часть факта в файле: по архивам видно её настоящий ритм
        // (вечером лента, утром чаты), а в промпте день и так виден целиком
        String stamped = java.time.LocalTime.now(clock)
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")) + " " + entry;
        try {
            LocalDate today = LocalDate.now(clock);
            boolean fresh = !Files.exists(store);
            if (!fresh) {
                List<String> lines = Files.readAllLines(store, StandardCharsets.UTF_8);
                LocalDate fileDay = lines.isEmpty() ? null : parseDay(
                        lines.get(0).strip().replaceFirst("^day ", ""));
                if (fileDay == null || !fileDay.equals(today)) {
                    // обрезаем файл только если вчерашний день реально сохранён:
                    // иначе сбой архивации молча уничтожал бы вчерашние факты.
                    // Если архив не удался — сегодняшнюю запись не пишем вовсе:
                    // иначе она ляжет под вчерашний заголовок и завтра уедет в
                    // чужой архив как вчерашняя.
                    boolean archived = fileDay == null || archive(lines, fileDay);
                    if (!archived) {
                        log.warn("Вчерашний день не заархивирован — пропускаю запись факта, чтобы не смешать дни");
                        return;
                    }
                    fresh = true;
                }
            }
            if (fresh) {
                ru.rainedev.raine.storage.AtomicFiles.writeString(store, "day " + today + "\n" + stamped + "\n");
                return;
            }
            Files.writeString(store, stamped + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("Не удалось сохранить факт дня: {}", e.getMessage());
        }
    }

    synchronized void add(List<Message> history) {
        refreshDay();
        var calls = new HashMap<String, String>();
        for (Message message : history) {
            if (message.role() == Message.Role.ASSISTANT) {
                calls.clear();
                for (var call : message.toolCallsOrEmpty()) {
                    if (call.name() != null && !Toolbox.FINISHING.contains(call.name())) {
                        calls.put(call.id(), call.name());
                    }
                }
            } else if (message.role() == Message.Role.TOOL) {
                String name = calls.get(message.toolCallId());
                if (name != null && message.content() != null && !message.content().isBlank()) {
                    // невыполненные вызовы не попадают даже в свежий след
                    // под заголовком «уже сделано»
                    if (completed(name, message.content())) {
                        // ключевые действия живут в отдельном маяке; в свежий
                        // след их не дублируем, иначе asPrompt показывает факт
                        // дважды (и SelfObservation считает его дважды)
                        if (!rememberIfKey(name, message.content())) {
                            String detail = name.equals("open_chat_by_id")
                                    ? message.content().lines().findFirst().orElse("") : message.content();
                            remember(name + ": " + detail);
                        }
                    }
                }
            }
        }
    }

    /** Служебное «не выполнилось»: не факт её дня и не повод для
     *  «you already did these» — иначе она «помнила бы» несделанное.
     *  Toolbox отказывает и по-русски: «Инструмент недоступен», «Не получилось»,
     *  «Rejected:». Без этих префиксов отказ попадал в факты дня как сделанное. */
    private static boolean isNotADoneAction(String content) {
        String text = content.strip();
        // «Not sent» — инструмент отказал до действия (LowQualityException:
        // пустой текст, слишком длинно): это не отправленное сообщение
        return text.startsWith("Not executed") || text.startsWith("Not sent")
                || text.startsWith("Not submitted") || text.startsWith("Not repeated")
                || text.startsWith("Couldn't")
                || text.startsWith("Failed") || text.startsWith("Read-only mode")
                || text.startsWith("Rejected:")
                // отказы доставки Telegram: «offline», «outcome UNKNOWN»,
                // «action PENDING» — это не отправленное сообщение
                || text.startsWith("Telegram is offline")
                || text.startsWith("Telegram submission")
                || text.startsWith("Telegram action")
                || text.startsWith("Forward outcome")
                || text.startsWith("Album submitted")
                || text.startsWith("Delivery journal")
                || text.startsWith("Cannot identify this Telegram action")
                // Инструменты отвечают отказом и обычной фразой, а не только
                // префиксами выше. Без них «Which address?» или «Attach only
                // one thing at a time» попадали в «what you actually did today»
                // как состоявшееся действие — ложная память о сделанном.
                || text.startsWith("Which ")
                || text.startsWith("What should ")
                || text.startsWith("You are already ")
                || text.startsWith("There is no ")
                || text.startsWith("Attach only ")
                || text.startsWith("A voice message cannot ")
                || text.startsWith("Choose and save ")
                || text.startsWith("No new message ")
                || text.startsWith("Filename must ")
                // аргументы/разрешения: это отказ до действия, а не факт дня
                || text.startsWith("Need ")
                || text.startsWith("No ") && !text.startsWith("No reply")
                || text.startsWith("Can't ")
                || text.startsWith("Cannot ")
                || text.startsWith("How long")
                || text.startsWith("Title is required")
                || text.startsWith("Latitude and longitude")
                || text.startsWith("Telegram doesn't ")
                || text.startsWith("Telegram requires ")
                || text.startsWith("You don't have permission")
                || text.startsWith("You can't ")
                || text.startsWith("error:")
                || text.startsWith("Error:")
                || text.startsWith("Инструмент")
                || text.startsWith("Не получилось")
                || text.startsWith("Не выполнено")
                || text.startsWith("Мост недоступен")
                || text.startsWith("Ошибка");
    }

    // У этих инструментов и отказ, и успех возвращаются обычной строкой.
    // «This post has no comment section» не означает, что комментарий оставлен.
    static boolean completed(String name, String content) {
        if (content == null || content.isBlank() || isNotADoneAction(content)) return false;
        String result = content.strip();
        return switch (name) {
            case "send_telegram_message" -> result.startsWith("Message sent to ")
                    || result.startsWith("Photo sent to ") || result.startsWith("Video sent to ")
                    || result.startsWith("Voice message sent to ") || result.startsWith("Already confirmed:");
            case "write_diary" -> result.startsWith("Diary page written.");
            case "call_user" -> result.startsWith("Outgoing voice call to ") && result.contains("started, call_id=");
            case "update_current_scene" -> result.startsWith("Current scene updated.");
            case "camoufox_fill" -> result.startsWith("Вписано в ");
            case "camoufox_type" -> result.startsWith("Введено:");
            case "post_story" -> result.startsWith("Story posted: ") || result.startsWith("Video story posted: ");
            case "send_album" -> result.startsWith("Album sent; message_ids=");
            case "send_live_location" -> result.startsWith("Live location shared for ");
            case "stop_live_location" -> result.startsWith("Live location stopped.");
            case "open_chat_by_id" -> !result.startsWith("Choose one chat to open")
                    && !result.startsWith("There is no chat with id ");
            case "leave_on_read" -> result.contains(" Reminder set for ");
            case "take_photo" -> result.startsWith("Photo generation started.");
            case "record_audio" -> result.startsWith("Voice message recorded.");
            case "comment_on_post" -> result.startsWith("Comment posted under the post in ");
            case "reply_to_story" -> result.startsWith("Story reply sent to ");
            case "forward_message" -> result.startsWith("Message forwarded to ")
                    || result.startsWith("Messages forwarded to ") || result.startsWith("Forward confirmed");
            case "edit_message_text" -> result.startsWith("Message ") && result.contains(" edited in ");
            case "send_silent_message" -> result.startsWith("Silent message sent to ");
            case "send_scheduled_message" -> result.startsWith("Message scheduled for ");
            default -> true;
        };
    }

    /** Действия, которые она сама потом вспомнит: где была и что делала.
     *  Неудачные и не выполненные вызовы фактом дня не становятся — иначе
     *  она «помнила бы» отправки, которых не было.
     *  @return true, если результат попал в маяк ключевых действий */
    private boolean rememberIfKey(String tool, String content) {
        boolean key = switch (tool) {
            // открыла сайт — факт дня; текст страницы не нужен, адрес в начале
            case "camoufox_open" -> true;
            // сцена: «дома», «в колледже» — сама сообщила, где находится
            case "update_current_scene" -> true;
            // фото и посты: вечером она должна помнить, что фотографировала
            case "take_photo", "post_story", "record_audio", "send_album" -> true;
            // страница личного дневника — тоже факт дня, и Habits считает её
            // по тому же имени; без этой ветки «писала дневник» не запоминалось
            case "write_diary" -> true;
            // отправленное сообщение — главный факт дня: «кому и что написала»
            case "send_telegram_message", "send_silent_message", "send_protected_message",
                 "send_scheduled_message", "comment_on_post", "reply_to_story" -> true;
            // голосовое общение и правки своих сообщений
            case "call_user", "edit_message_text", "forward_message" -> true;
            // напечатала текст в браузере (ВК/TikTok/комментарии) — след
            // переписки не по-телефонному
            case "camoufox_type", "camoufox_fill" -> true;
            default -> false;
        };
        if (!key) return false;
        String entry = (tool + ": " + content).strip().replaceAll("\\s+", " ");
        // длинные результаты (страница сайта) не вытесняют мелкие факты:
        // берём начало, где адресат/адрес/текст. head, а не substring: факт
        // с эмодзи на границе оставлял бы непарный суррогат в промпте
        entry = truncate(entry);
        // сначала запись в файл: он может сменить день и очистить очередь,
        // и событие, из-за которого наступил новый день, не должно потеряться
        persist(entry);
        if (keyEvents.size() == MAX_KEY_EVENTS) keyEvents.removeFirst();
        keyEvents.addLast(entry);
        return true;
    }

    /** Обрезка до {@link #MAX_ENTRY_CHARS} с многоточием, без полусуррогата. */
    private static String truncate(String entry) {
        return entry.length() <= MAX_ENTRY_CHARS ? entry
                : ru.rainedev.raine.phone.ControlMarkers.head(entry, MAX_ENTRY_CHARS - 1) + "…";
    }

    synchronized void remember(String entry) {
        refreshDay();
        entry = entry.strip().replaceAll("\\s+", " ");
        if (entries.size() == MAX_ENTRIES) entries.removeFirst();
        entries.addLast(truncate(entry));
    }

    /** Считаем сохранённые действия до обрезки текста под бюджет промпта. */
    synchronized long countActions(String prefix) {
        refreshDay();
        return java.util.stream.Stream.concat(entries.stream(), keyEvents.stream())
                .filter(entry -> entry.startsWith(prefix))
                .count();
    }

    synchronized String asPrompt(int tokenBudget) {
        refreshDay();
        if (entries.isEmpty() && keyEvents.isEmpty()) return "";
        int remaining = Math.min(tokenBudget, MAX_PROMPT_CHARS / 3) * 3;
        var selected = new ArrayDeque<String>();
        // бюджет делим пополам: факты дня не вытесняют свежий след текущего
        // момента, а он — факты дня; оба вида важны по-своему
        int keyBudget = remaining / 2;
        for (var it = keyEvents.descendingIterator(); it.hasNext() && keyBudget > 2; ) {
            String entry = it.next();
            if (entry.length() + 2 > keyBudget) {
                if (!selected.isEmpty()) break;
                entry = ru.rainedev.raine.phone.ControlMarkers.head(entry, keyBudget - 3) + "…";
            }
            selected.addFirst(entry);
            keyBudget -= entry.length() + 2;
        }
        // неизрасходованную половину отдаём свежим записям
        remaining -= (remaining / 2) - Math.max(0, keyBudget);
        for (var it = entries.descendingIterator(); it.hasNext() && remaining > 2; ) {
            String entry = it.next();
            if (entry.length() + 2 > remaining) {
                if (!selected.isEmpty()) break;
                entry = ru.rainedev.raine.phone.ControlMarkers.head(entry, remaining - 3) + "…";
            }
            selected.addFirst(entry);
            remaining -= entry.length() + 2;
        }
        // Бюджет мог оказаться нулевым или отрицательным (очень маленький
        // context_token_limit): тогда в selected ничего не попало, и заголовок
        // «вот что ты сегодня делала» без единого факта только путал бы
        if (selected.isEmpty()) {
            return "";
        }
        return "What you actually did today (facts to stay consistent with — you already did these, "
                + "don't claim you didn't). Recent activity from earlier moments may continue:\n- "
                + String.join("\n- ", selected);
    }
}
