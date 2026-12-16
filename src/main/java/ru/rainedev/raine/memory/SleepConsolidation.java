package ru.rainedev.raine.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

/**
 * Пересматривает память во сне: близкие записи сводятся вместе, уточняются
 * и переписываются заново — так же, как человеческая память за ночь.
 * <p>
 * Обычно берётся самое свежее, но иногда всплывает что-то давнее и случайное.
 * Это не причуда: именно так во сне и вспоминается позорный случай трёхлетней
 * давности, а заодно старые записи изредка пересматриваются вместе с новыми.
 */
public final class SleepConsolidation {

    private static final Logger log = LoggerFactory.getLogger(SleepConsolidation.class);

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    /** Насколько часто берётся свежая запись, а не случайная. */
    private static final double RECENT_CHANCE = 0.8;

    /** Короче — обрывок, а не мысль. */
    private static final int MIN_ENTRY_LENGTH = 10;

    private static final int MAX_ATTEMPTS = 3;

    /** Записи с такой уверенностью — установленные факты, их не переписывают. */
    private static final double FACT = 0.9999;

    /** Такой уверенностью модель помечает то, что стоит забыть. */
    private static final double FORGET = -1;

    /** Внутренние предохранители бюджета ночи: конфигом больше не задаются.
     *  Это не поведение модели, а защита от бесконечной траты токенов во сне. */
    public static final int MAX_REQUESTS_PER_NIGHT = 20;
    public static final long MAX_TOKENS_PER_NIGHT = 100_000;
    public static final int MAX_BODY_LENGTH = 8000;

    private final Diary diary;
    private final LlmClient llm;
    private final java.util.function.Supplier<String> prompt;
    private final Path archive;
    private final int maxBodyLength;
    private final RandomGenerator random;
    private final int maxRequests;
    private final long maxTokens;
    private int requests;
    private long tokens;
    private Instant deadline;
    private BooleanSupplier interrupted;

    private boolean allowed() {
        // эмбеддинги тоже стоят токенов: без этого ночной лимит считал только
        // ответы chat, а векторы были «бесплатны» — дренаж после каждого вызова
        tokens += llm.drainEmbeddingTokens();
        return requests < maxRequests && tokens < maxTokens
                && Instant.now().isBefore(deadline) && !interrupted.getAsBoolean()
                && !Thread.currentThread().isInterrupted();
    }

    public SleepConsolidation(Diary diary, LlmClient llm, String prompt, Path archive,
                              int maxBodyLength, RandomGenerator random) {
        this(diary, llm, () -> prompt, archive, maxBodyLength, random);
    }

    public SleepConsolidation(Diary diary, LlmClient llm, java.util.function.Supplier<String> prompt, Path archive,
                              int maxBodyLength, RandomGenerator random) {
        this(diary, llm, prompt, archive, maxBodyLength, random,
                MAX_REQUESTS_PER_NIGHT, MAX_TOKENS_PER_NIGHT);
    }

    public SleepConsolidation(Diary diary, LlmClient llm, java.util.function.Supplier<String> prompt, Path archive,
                              int maxBodyLength, RandomGenerator random, int maxRequests, long maxTokens) {
        if (maxRequests < 1 || maxTokens < 1) throw new IllegalArgumentException("Limits must be positive");
        this.maxRequests = maxRequests;
        this.maxTokens = maxTokens;
        this.diary = diary;
        this.llm = llm;
        this.prompt = prompt;
        this.archive = archive;
        this.maxBodyLength = maxBodyLength;
        this.random = random;
    }

    /**
     * @param budget   сколько времени можно потратить
     * @param wokeUp   если вернёт true, работа прекращается: её позвали
     */
    public void run(Duration budget, BooleanSupplier wokeUp) {
        if (budget.isZero() || budget.isNegative() || wokeUp.getAsBoolean()) return;
        requests = 0;
        // Клиент общий с дневными запросами. Ночной лимит начинается здесь.
        llm.drainEmbeddingTokens();
        tokens = 0;
        deadline = Instant.now().plus(budget);
        interrupted = wokeUp;
        diary.reload();
        if (diary.isEmpty()) {
            return;
        }

        // работаем со снимком: записи выбывают по мере пересмотра
        List<DiaryEntry> pending = new ArrayList<>(diary.query(new double[0]).stream().map(Diary.Match::entry)
                .filter(entry -> entry.metadata().confidence() < FACT).toList());
        pending.sort((a, b) -> DiaryEntry.compareIds(b.id(), a.id()));

        int reviewed = 0;
        while (!pending.isEmpty() && allowed()) {
            DiaryEntry target = take(pending);
            List<DiaryEntry> group = gather(target, pending);

            log.info("Свожу {} записей ({} знаков)", group.size(),
                    group.stream().mapToInt(entry -> entry.body().length()).sum());
            String rewritten = ask(group);
            if (rewritten.isEmpty()) {
                continue;
            }
            StoreResult stored = store(rewritten);
            if (!stored.complete()) {
                log.warn("Пересмотр не сохранён полностью — исходные записи остаются активными");
                break;
            }
            int saved = stored.saved();
            synchronized (diary) {
                var moved = new LinkedHashMap<Path, Path>();
                try {
                    retire(group, moved);
                } catch (IOException | RuntimeException failure) {
                    rollback(stored.created(), moved);
                    log.warn("Архивация не удалась ({}), откатываю замены", failure.getMessage());
                    continue;
                }
            }
            reviewed += group.size();
            log.info("Во сне пересмотрено {} записей, на их месте {}", group.size(), saved);
        }

        // Последние эмбеддинги store() больше не встретят allowed(): без
        // этого их токены оставались в счётчике клиента и списывались в
        // бюджет следующей ночи.
        tokens += llm.drainEmbeddingTokens();
        diary.reload();
        if (reviewed > 0) {
            log.info("Сон закончен, пересмотрено записей: {}", reviewed);
        }
    }

    /** Чаще всего — самое свежее, изредка — что-то случайное из давнего. */
    private DiaryEntry take(List<DiaryEntry> pending) {
        int index = random.nextDouble() < RECENT_CHANCE ? 0 : random.nextInt(pending.size());
        return pending.remove(index);
    }

    /** Ниже этого — записи ни при чём: слить их с группой значило бы стирать память.
     *  Это сырая близость по смыслу (как diary_min_relatedness 0.8 — строже),
     *  а не сглаженная с тускнением: та же шкала, что у порога вспоминания. */
    private static final double MIN_RELATEDNESS = 0.85;

    /** Собирает вокруг записи то, что с ней связано: вместе их и пересматривают. */
    private List<DiaryEntry> gather(DiaryEntry target, List<DiaryEntry> pending) {
        List<DiaryEntry> group = new ArrayList<>();
        group.add(target);

        int length = target.body().length();
        // queryAll уже упорядочен по близости и не пересчитывает векторы
        // всего дневника по сети в обход бюджета ночного пересмотра.
        List<Diary.Match> relatedMatches = diary.queryAll(target.embedding());
        for (Diary.Match match : relatedMatches) {
            // нечисловая близость (битая запись) не должна ни проходить порог,
            // ни сбивать сортировку — просто пропускаем её
            if (!Double.isFinite(match.relatedness())) {
                continue;
            }
            // пол связности: query() возвращает ВСЕ записи без порога, и без
            // этой проверки одна ночь сливала бы в мега-записи десятки
            // несвязанных воспоминаний — необратимо
            if (match.relatedness() < MIN_RELATEDNESS) {
                break;   // список отсортирован по связности — дальше только хуже
            }
            DiaryEntry related = match.entry();
            if (related.body().length() > maxBodyLength - length) continue;
            if (related.id().equals(target.id()) || related.metadata().confidence() >= FACT) {
                continue;
            }
            // сравниваем по id: equals записи смотрит на double[] по ссылке,
            // а пересчитанный вектор — уже другой массив
            boolean removed = pending.removeIf(entry -> entry.id().equals(related.id()));
            if (!removed) {
                continue;
            }
            group.add(related);
            length += related.body().length();
        }
        return group;
    }

    private String ask(List<DiaryEntry> group) {
        StringBuilder body = new StringBuilder();
        for (DiaryEntry entry : group) {
            if (!body.isEmpty()) {
                body.append("\n\n---\n\n");
            }
            body.append("{\"confidence\":").append(entry.metadata().confidence()).append("}\n")
                    .append(entry.body()).append('\n');
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                if (!allowed()) return "";
                requests++;
                // При обрезанном ответе повторять тот же запрос бессмысленно:
                // модель с большой вероятностью снова упрётся в тот же предел.
                String retryHint = attempt == 1 ? ""
                        : "\n\nYour previous answer was cut off by the length limit. Rewrite it "
                          + "more briefly: fewer and shorter entries, same facts and format.";
                var response = llm.chat(prompt.get(), List.of(Message.user(body + retryHint)), null);
                tokens += response.totalTokens();
                if (ModelText.invalidMemoryReply(response)) return "";
                if (response.truncated()) {
                    // Обрезанный ответ нельзя класть на место старых записей:
                    // retire() убрал бы целые воспоминания ради половины.
                    log.warn("Пересмотр памяти обрезан по длине, попытка {}", attempt);
                    continue;
                }
                String answer = response.text();
                if (answer != null && !answer.isBlank() && !ModelText.looksLikeToolCall(answer)) {
                    return answer;
                }
            } catch (RuntimeException e) {
                log.debug("Пересмотр не удался, попытка {}: {}", attempt, e.getMessage());
            }
        }
        return "";
    }

    private record Replacement(String text, double confidence, double[] embedding) {}
    private record StoreResult(List<DiaryEntry> created, boolean complete) {
        int saved() { return created.size(); }
    }

    /**
     * Обратная операция к «сохранил новое + убрал старое в архив»: возвращает
     * заархивированное обратно и стирает только что созданные замены. После неё
     * дневник ровно в том виде, в каком был до пересмотра этой группы.
     */
    private void rollback(List<DiaryEntry> created, Map<Path, Path> moved) {
        for (var entry : moved.entrySet()) {
            Path active = entry.getKey();
            Path archived = entry.getValue();
            try {
                if (!Files.exists(active) && Files.exists(archived)) {
                    Files.move(archived, active);
                }
            } catch (IOException e) {
                log.warn("Не удалось вернуть запись {} из архива: {}", active, e.getMessage());
            }
        }
        for (DiaryEntry entry : created) {
            try {
                Files.deleteIfExists(diary.directory().resolve(entry.id() + ".md"));
            } catch (IOException e) {
                log.warn("Не удалось стереть замену {}: {}", entry.id(), e.getMessage());
            }
        }
        diary.reload();
    }

    private StoreResult store(String answer) {
        List<Replacement> replacements = new ArrayList<>();
        boolean explicitForget = false;
        // Validate the entire answer and compute every embedding before writing anything.
        try {
            // модель может начать ответ прямо с разделителя: split("\n---")
            // его не отрезает, первая запись теряла confidence и хранила
            // "---" с JSON-метаданными в теле памяти
            String normalized = answer.strip();
            if (normalized.startsWith("---")) {
                normalized = normalized.replaceFirst("^-{3,}[\\s]*", "");
            }
            for (String chunk : normalized.split("(?m)^\\s*---\\s*$")) {
                String text = chunk.strip();
                if (text.isEmpty()) continue;
                double confidence = 0;
                if (text.startsWith("{")) {
                    // заголовком считаем только успешно распарсенный объект
                    // с полем confidence: запись, начинающаяся с «{», но
                    // таким объектом не являющаяся (JSON-цитата, код), иначе
                    // обрывала весь заход
                    int end = text.indexOf('}');
                    if (end > 0) {
                        JsonNode meta = null;
                        try {
                            meta = MAPPER.readTree(text.substring(0, end + 1));
                        } catch (IOException ignored) {
                            // Неоднозначный заголовок не должен решать судьбу записи.
                            // Цитата кода без confidence по-прежнему остаётся текстом.
                            if (text.substring(0, end).contains("\"confidence\"")) {
                                return new StoreResult(List.of(), false);
                            }
                        }
                        // заголовок — распарсенный объект с полем confidence.
                        // Числом его пишут не все модели («high», null): такая
                        // строка иначе оставалась бы в теле воспоминания навсегда
                        if (meta != null && meta.isObject() && meta.has("confidence")) {
                            JsonNode value = meta.path("confidence");
                            if (value.isNumber()) {
                                confidence = value.asDouble();
                                // Удаление из активной памяти требует ровно -1.
                                // Ошибочная шкала или округление не означают забывание.
                                if (confidence < -0.99 && (meta.size() != 1
                                        || value.decimalValue().compareTo(java.math.BigDecimal.ONE.negate()) != 0)) {
                                    return new StoreResult(List.of(), false);
                                }
                            }
                            if (!Double.isFinite(confidence)) return new StoreResult(List.of(), false);
                            text = text.substring(end + 1).strip();
                        }
                    }
                }
                if (confidence == FORGET) {
                    explicitForget = true;
                    continue;
                }
                if (text.length() < MIN_ENTRY_LENGTH || !allowed()) return new StoreResult(List.of(), false);
                requests++;
                double[] vector = llm.embedding(text);
                if (vector == null || vector.length == 0) return new StoreResult(List.of(), false);
                for (double value : vector) if (!Double.isFinite(value)) return new StoreResult(List.of(), false);
                replacements.add(new Replacement(text, Math.clamp(confidence, -0.99, 0.99), vector));
            }
            if (replacements.isEmpty() && !explicitForget) return new StoreResult(List.of(), false);
            if (!Instant.now().isBefore(deadline) || interrupted.getAsBoolean()
                    || Thread.currentThread().isInterrupted()) return new StoreResult(List.of(), false);
            List<DiaryEntry> created = new ArrayList<>();
            try {
                for (Replacement replacement : replacements) {
                    created.add(diary.save(replacement.text(), replacement.embedding(), replacement.confidence()));
                }
            } catch (RuntimeException failure) {
                // Удаляем каждую запись отдельно: если delete одного файла
                // бросит IOException, reload() всё равно обязан состояться,
                // иначе созданные замены останутся в памяти рядом с
                // неархивированными оригиналами.
                try {
                    for (DiaryEntry entry : created) {
                        try {
                            Files.deleteIfExists(diary.directory().resolve(entry.id() + ".md"));
                        } catch (IOException unableToDelete) {
                            log.warn("Не удалось откатить запись {}: {}", entry.id(), unableToDelete.getMessage());
                        }
                    }
                } finally {
                    diary.reload();
                }
                throw failure;
            }
            return new StoreResult(List.copyOf(created), true);
        } catch (RuntimeException failure) {
            log.warn("Замена памяти не сохранена: {}", failure.getMessage());
            return new StoreResult(List.of(), false);
        }
    }

    /**
     * Пересмотренные записи убираются в архив, а не удаляются. Алгоритм
     * переписывает память необратимо, и возможность вернуться назад дороже
     * места на диске.
     */
    private void retire(List<DiaryEntry> group, Map<Path, Path> moved) throws IOException {
        Files.createDirectories(archive);
        for (DiaryEntry entry : group) {
            if (entry.metadata().confidence() >= FACT) continue;
            Path file = diary.directory().resolve(entry.id() + ".md");
            // Во время сетевого запроса запись могли отредактировать или закрепить
            // как факт. Подмена исходника требует отката всей группы.
            DiaryEntry current = Diary.parse(file);
            if (!current.body().equals(entry.body())
                    || current.metadata().confidence() != entry.metadata().confidence()) {
                throw new IOException("Запись " + entry.id() + " изменилась во время пересмотра");
            }
            Path destination = archive.resolve(file.getFileName());
            // Старый архив может содержать тот же секундный id. Сохраняем обе версии.
            if (Files.exists(destination, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                destination = archive.resolve(entry.id() + "-" + java.util.UUID.randomUUID() + ".md");
            }
            Files.move(file, destination);
            moved.put(file, destination);
            diary.remove(entry.id());
        }
    }
}
