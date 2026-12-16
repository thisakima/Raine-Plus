package ru.rainedev.raine.memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

/**
 * Сны — обрывки дня, пережитые ночью заново.
 * <p>
 * Человек видит сны не каждую ночь и не помнит их все, но приснившееся
 * остаётся с ним с утра: место из вчерашней ленты, разговор, мысль, которая
 * крутилась. Здесь сон собирается из тех же материалов, что и память:
 * записи дневника, след увиденного в сети, сильное чувство — модель
 * переплетает их в связный обрывок. Файл на ночь одну, утром он виден ей
 * как факт её ночи — без «надо бы осмыслить».
 */
public final class DreamJournal {

    private static final Logger log = LoggerFactory.getLogger(DreamJournal.class);

    /** Сны снятся не каждую ночь: как у человека. */
    private static final double DREAM_CHANCE = 0.7;

    /** Приснившееся держится с утра до вечера и растворяется. */
    private static final Duration MEMORY_SPAN = Duration.ofHours(16);

    /** Записей дня в материал сна — больше сон не выдержит, превратится в отчёт. */
    private static final int MAX_SOURCES = 5;

    private final Path dir;
    private final LlmClient llm;
    private final java.util.function.Supplier<String> prompt;
    private final RandomGenerator random;

    public DreamJournal(Path dir, LlmClient llm, java.util.function.Supplier<String> prompt,
                        RandomGenerator random) {
        this.dir = dir;
        this.llm = llm;
        this.prompt = prompt;
        this.random = random;
    }

    /**
     * Пытается увидеть сон из материалов дня. Зовётся ночью, после консолидации;
     * не каждую ночь и не под позвавшего её.
     * @return true, если сон приснился и записан
     */
    public boolean dream(Diary diary, ru.rainedev.raine.core.SocialMemory social,
                         ru.rainedev.raine.core.EmotionalResidue residue,
                         BooleanSupplier interrupted) {
        // её позвали или останавливают — сон не должен держать поток
        if (interrupted.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            return false;
        }
        if (random.nextDouble() > DREAM_CHANCE) {
            return false;   // tonight, no dreams remembered
        }
        String material = material(diary, social, residue);
        if (material.isBlank()) {
            return false;
        }
        List<Message> conversation = List.of(Message.user(material + "\n\n" + prompt.get()));
        try {
            ChatResponse response = llm.chat("", conversation, null);
            // запрос мог длиться минуты: за это время могли позвать
            if (interrupted.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                return false;
            }
            if (ModelText.invalidMemoryReply(response)) return false;
            if (response.truncated()) {
                // Обрезанный сон — обрывок без конца; лучше не приснился.
                log.debug("Сон обрезан по длине — не записываю");
                return false;
            }
            String text = response.text() == null ? "" : response.text().strip();
            if (text.isBlank()) {
                return false;
            }
            if (ru.rainedev.raine.memory.ModelText.looksLikeToolCall(text)) {
                log.warn("Сон пришёл разметкой вызова инструмента — не записываю");
                return false;
            }
            // сон мог писаться до полуночи или после: имя файла — по факту записи
            try {
                save(text);
            } catch (IOException e) {
                log.warn("Сон приснился, но не записался: {}", e.getMessage());
                return false;
            }
            log.info("Приснился сон ({} знаков)", text.length());
            return true;
        } catch (RuntimeException e) {
            // сон — не обязанность: не приснился, и ладно
            log.debug("Сон не приснился: {}", e.getMessage());
            return false;
        }
    }

    /** Факт для утра: приснившееся остаётся с ней, но ничего не требует. */
    public String asMorningFact() {
        String text = latest();
        if (text.isBlank()) {
            return "";
        }
        return "<your_dream>\nLast night you dreamed:\n" + text
                + "\nDreams rarely mean anything specific — it may simply stay with you "
                + "as a mood, or go unremarked.\n</your_dream>";
    }

    /** Приснившееся живёт с утра; старше — растворилось, как у человека. */
    private String latest() {
        try {
            if (!Files.isDirectory(dir)) {
                return "";
            }
            // Сортируем от новых к старым и возвращаем первый читаемый в
            // пределах суток: один битый файл не должен прятать прошлый сон.
            java.util.List<Path> files;
            try (var stream = Files.list(dir)) {
                files = stream.filter(f -> f.getFileName().toString().endsWith(".txt"))
                        .sorted(java.util.Comparator.comparingLong(
                                (Path f) -> {
                                    try {
                                        return Files.getLastModifiedTime(f).toMillis();
                                    } catch (IOException e) {
                                        return Long.MIN_VALUE;
                                    }
                                }).reversed())
                        .toList();
            }
            for (Path file : files) {
                long modified;
                try {
                    modified = Files.getLastModifiedTime(file).toMillis();
                } catch (IOException unreadable) {
                    continue;
                }
                if (System.currentTimeMillis() - modified > MEMORY_SPAN.toMillis()) {
                    return "";   // самый свежий уже растворился — старые тем более
                }
                try {
                    return Files.readString(file, StandardCharsets.UTF_8).strip();
                } catch (IOException unreadable) {
                    log.debug("Сон {} не прочитался: {}", file.getFileName(), unreadable.getMessage());
                }
            }
            return "";
        } catch (IOException | java.io.UncheckedIOException e) {
            // Files.list оборачивает ошибку итерации в UncheckedIOException
            log.debug("Сон не вспомнился: {}", e.getMessage());
            return "";
        }
    }

    /** Материал: обрывки дня — дневник, след сети, чувство. Без пересказа. */
    private String material(Diary diary, ru.rainedev.raine.core.SocialMemory social,
                            ru.rainedev.raine.core.EmotionalResidue residue) {
        StringBuilder out = new StringBuilder();
        List<String> pieces = new ArrayList<>();
        try {
            // query с пустым вектором сортирует по уверенности, а не по свежести:
            // «последние» в нём — наименее уверенные. Для сна нужны свежие
            // записи дня, поэтому сортируем по id (id — время создания)
            List<DiaryEntry> recent = diary.query(new double[0]).stream()
                    .map(Diary.Match::entry)
                    // сон собирается из сегодняшних обрывков, а не из самых
                    // свежих записей вообще: после недели тишины «свежая»
                    // запись всё равно не про этот день
                    .filter(DreamJournal::fromLastDay)
                    .sorted((a, b) -> DiaryEntry.compareIds(b.id(), a.id()))
                    .limit(MAX_SOURCES)
                    .toList();
            for (DiaryEntry entry : recent) {
                pieces.add("- " + entry.body().strip().replace("\n", " "));
            }
        } catch (RuntimeException ignored) {
            // дневник мог быть занят пересчётом — сон соберётся из остального
        }
        String feed = social != null ? social.asPrompt() : "";
        if (!feed.isBlank()) {
            // пара строк следа сети — то, что глаза видели перед сном
            for (String line : feed.split("\n")) {
                if (line.startsWith("- ")) {
                    pieces.add("- " + line.substring(2).strip());
                }
                if (pieces.size() >= MAX_SOURCES + 2) {
                    break;
                }
            }
        }
        if (residue != null) {
            residue.dominant().ifPresent(feeling ->
                    pieces.add("- the feeling you went to sleep with: " + feeling.label()
                            + (feeling.why() == null || feeling.why().isBlank() ? "" : " — " + feeling.why())));
        }
        if (pieces.isEmpty()) {
            return "";
        }
        out.append("Today's leftovers (the raw material of tonight's dream):\n");
        pieces.forEach(piece -> out.append(piece).append('\n'));
        return out.toString();
    }

    private static boolean fromLastDay(DiaryEntry entry) {
        try {
            long epoch = Long.parseLong(entry.id());
            return epoch >= java.time.Instant.now().minus(Duration.ofHours(24)).getEpochSecond();
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private void save(String text) throws IOException {
        Files.createDirectories(dir);
        // имя — дата на момент записи: ночь могла пересечь полночь,
        // и сон принадлежит утру, в которое её вспомнили
        Path file = dir.resolve(LocalDate.now() + ".txt");
        // атомарно, как остальная память: падение посреди записи оставило бы
        // обрезанный файл, который latest() показал бы как «сон»
        ru.rainedev.raine.storage.AtomicFiles.writeString(file, text);
    }
}
