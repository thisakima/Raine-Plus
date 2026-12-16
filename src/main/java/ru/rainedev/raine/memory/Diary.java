package ru.rainedev.raine.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Долгая память: записи в markdown с вектором в заголовке.
 * <p>
 * Формат совместим с прежним хранилищем, поэтому накопленный дневник
 * читается как есть, без переноса и пересчёта.
 */
public final class Diary {

    private static final Logger log = LoggerFactory.getLogger(Diary.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SEPARATOR = "---";

    /** Насколько уверенность записи влияет на её место в выдаче. */
    private static final double CONFIDENCE_FACTOR = 0.01;

    private final Path dir;
    private final Map<String, DiaryEntry> entries = new LinkedHashMap<>();

    /**
     * Записи, убранные из выдачи через {@link #take}: файл на диске на месте,
     * но искать они до перезагрузки не должны — иначе одна и та же запись
     * жевалась бы по кругу. Проверка на плагиат при этом обязана их видеть:
     * пересказ, сохранённый по результатам разговора, иначе считал бы себя
     * новым и записывался поверх оригинала — дневник задваивался.
     */
    private final Map<String, DiaryEntry> taken = new LinkedHashMap<>();

    /** Считает вектор для записи, у которой его не оказалось. */
    @FunctionalInterface
    public interface Embedder {
        double[] embed(String text);
    }

    private volatile Embedder embedder;

    public Diary(Path dir) {
        this.dir = dir;
        reload();
    }

    public synchronized void embedder(Embedder embedder) {
        this.embedder = embedder;
    }

    public Path directory() {
        return dir;
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized boolean isEmpty() {
        return entries.isEmpty();
    }

    /** Убирает запись из памяти (файл уже перемещён/удалён вызывающим). */
    public synchronized void remove(String id) {
        entries.remove(id);
        // иначе запись, отданная take(), останется в query() до следующего reload
        taken.remove(id);
    }

    /** Перечитывает каталог. Битые файлы пропускаются, а не роняют запуск. */
    public synchronized void reload() {
        entries.clear();
        taken.clear();
        if (!Files.isDirectory(dir)) {
            log.info("Каталог дневника {} пуст — память начинается с нуля", dir);
            return;
        }
        long startedAt = System.currentTimeMillis();
        try (Stream<Path> files = Files.list(dir)) {
            // полтысячи файлов по три тысячи чисел в каждом: по одному это
            // ощутимая пауза на запуске, а разбираются они независимо
            // порядок в дневнике сохраняется, а разбор идёт вперемешку: каждая
            // запись читается сама по себе и других не ждёт
            files.filter(path -> path.getFileName().toString().endsWith(".md"))
                    .sorted()
                    .toList()
                    .parallelStream()
                    .map(Diary::readQuietly)
                    .flatMap(java.util.Optional::stream)
                    .sorted((a, b) -> DiaryEntry.compareIds(a.id(), b.id()))
                    .forEachOrdered(entry -> entries.put(entry.id(), entry));
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось прочитать дневник " + dir, e);
        }
        log.info("Дневник загружен: {} записей за {} мс", entries.size(), System.currentTimeMillis() - startedAt);
    }

    private static java.util.Optional<DiaryEntry> readQuietly(Path file) {
        try {
            return java.util.Optional.of(parse(file));
        } catch (RuntimeException | IOException e) {
            log.warn("Пропускаю повреждённую запись {}: {}", file.getFileName(), e.getMessage());
            return java.util.Optional.empty();
        }
    }

    private static DiaryEntry parse(Path file) throws IOException {
        String raw = Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
        String[] lines = raw.split("\n", 4);
        if (lines.length < 4 || !SEPARATOR.equals(lines[0].strip()) || !SEPARATOR.equals(lines[2].strip())) {
            throw new IllegalArgumentException("не найден заголовок с метаданными");
        }
        JsonNode meta = MAPPER.readTree(lines[1]);
        JsonNode vector = meta.path("embedding");
        double[] embedding = new double[vector.isArray() ? vector.size() : 0];
        boolean anySignal = false;
        for (int i = 0; i < embedding.length; i++) {
            JsonNode value = vector.get(i);
            // asDouble() на строке/null/bool молча даёт 0/1: длина совпадает,
            // withEmbedding считает вектор целым, и запись навсегда остаётся
            // нерелевантной. Нечисловой элемент — повод пересчитать вектор.
            if (value == null || !value.isNumber() || !Double.isFinite(value.doubleValue())) {
                embedding = new double[0];
                break;
            }
            embedding[i] = value.doubleValue();
            anySignal |= embedding[i] != 0;
        }
        // Нулевой вектор правильной длины иначе никогда не пересчитается.
        if (!anySignal) embedding = new double[0];
        double score = meta.path("score").asDouble(0);
        double confidence = meta.path("confidence").asDouble(0);
        String id = file.getFileName().toString().replaceFirst("\\.md$", "");
        return new DiaryEntry(id, lines[3].strip(), embedding, new DiaryEntry.Metadata(
                Double.isFinite(score) ? score : 0,
                Double.isFinite(confidence) ? confidence : 0,
                meta.path("lastUsed").asText("never"),
                meta.path("usageCount").asInt(0)));
    }

    /**
     * Найденная запись и то, насколько она близка запросу.
     *
     * @param relatedness чистая близость по смыслу: к ней применяются пороги
     *                    (вспоминание, плагиат, слияние во сне)
     * @param ranking     relatedness с учётом тускнения: только порядок выдачи
     */
    public record Match(DiaryEntry entry, double relatedness, double ranking) {
        /** Совместимый конструктор: без тускнения обе величины равны. */
        public Match(DiaryEntry entry, double relatedness) {
            this(entry, relatedness, relatedness);
        }
    }

    /**
     * Все записи по убыванию близости. Порог применяет вызывающий — он у него плавающий.
     * @param vector пустой — значит спрашивают не «что похоже», а «покажи всё»:
     *               так перебирают дневник для порыва и для пересмотра во сне.
     *               Досчитывать векторы в этом случае незачем — сравнивать
     *               всё равно не с чем, а обращений к сети выходит по числу
     *               записей
     
     */
    public List<Match> query(double[] vector) {
        List<DiaryEntry> snapshot;
        synchronized (this) {
            snapshot = List.copyOf(entries.values());
        }
        // досчёт вектора — сетевой вызов: под монитором он тормозил бы весь
        // дневник (сон, прилив, пересказ на другом потоке). Лок держим только
        // на снапшот и на запись досчитанного
        List<Match> matches = new ArrayList<>(snapshot.size());
        long now = System.currentTimeMillis();
        for (DiaryEntry entry : snapshot) {
            DiaryEntry ready = vector.length == 0 ? entry : withEmbedding(entry, vector.length);
            // близость — чистая: порог (diary_min_relatedness, 0.8) применяется
            // к ней. Уверенность и тускнение двигают только ранжирование, иначе
            // пороги вспоминания и плагиата жили бы на разных шкалах.
            double relatedness = Similarity.cosine(vector, ready.embedding());
            // тускнение — только для ранжирования: давняя мелочь уходит вниз
            // выдачи, но остаётся вспоминаемой, если точно в тему
            double ranking = (relatedness + ready.metadata().confidence() * CONFIDENCE_FACTOR)
                    * fadeFactor(ready, now);
            matches.add(new Match(ready, relatedness, ranking));
        }
        matches.sort(Comparator.comparingDouble(Match::ranking).reversed());
        return matches;
    }

    /**
     * Возрастной множитель близости. Не трогает ничего моложе месяца; для
     * нетронутой записи период полужизни — 45 дней, для использованной —
     * 60/120/240 в зависимости от score: то, к чему возвращались, помнится
     * живым неделями дольше. Не удаляет ничего — только убирает вниз выдачи:
     * вспомнить можно и тусклое, если оно точно в тему (порог применяется
     * к чистой близости, а не к этому множителю).
     */
    static double fadeFactor(DiaryEntry entry, long nowMillis) {
        long created;
        try {
            created = Long.parseLong(entry.id()) * 1000L;
        } catch (NumberFormatException e) {
            return 1.0; // id не эпоха — возраст не знаем, не тускним
        }
        // Id до 2020 года (1.58e12 мс) — рукотворные/тестовые: у них «возраст»
        // в полвека ничего осмысленного не значит, тускнить их нельзя.
        if (created < 1_580_000_000_000L || created > nowMillis) {
            return 1.0;
        }
        long ageDays = Math.max(0, (nowMillis - created) / 86_400_000L);
        if (ageDays < 30) {
            return 1.0; // месяц — память ещё не «давняя»
        }
        if (entry.metadata().usageCount() > 0) {
            // к записи возвращались: след укреплён, тускнеет вдвое-вчетверо
            // медленнее (score растёт при удачных попаданиях)
            // Отрицательный score значит «вспоминали не в тему»: такая запись
            // должна тускнеть быстрее, а Math.max(0, ...) делал её долговечнее
            // никогда не использованной (60 дней против 45).
            double halfLifeDays = 60.0 * Math.pow(2, Math.clamp(entry.metadata().score(), -1.0, 2.0));
            return Math.pow(0.5, ageDays / halfLifeDays);
        }
        // никогда не использованная: тускнеет быстрее всего
        return Math.pow(0.5, ageDays / 45.0);
    }

    /**
     * Полный набор записей, включая убранные из выдачи: для проверки на
     * повтор. В отличие от {@link #query} векторы не досчитываются —
     * у скрытых записей он уже есть.
     */
    public synchronized List<Match> queryAll(double[] vector) {
        List<Match> matches = new ArrayList<>(entries.size() + taken.size());
        for (DiaryEntry entry : List.copyOf(entries.values())) {
            matches.add(new Match(entry, Similarity.cosine(vector, entry.embedding())));
        }
        for (DiaryEntry entry : List.copyOf(taken.values())) {
            matches.add(new Match(entry, Similarity.cosine(vector, entry.embedding())));
        }
        matches.sort(Comparator.comparingDouble(Match::relatedness).reversed());
        return matches;
    }

    /**
     * Запись без вектора искать невозможно — она была бы невидима навсегда.
     * Поэтому вектор досчитывается при первой встрече и сохраняется.
     */
    private DiaryEntry withEmbedding(DiaryEntry entry, int expectedLength) {
        Embedder currentEmbedder = embedder;
        if (entry.embedding().length == expectedLength || currentEmbedder == null || entry.body().isBlank()) {
            return entry;
        }
        try {
            // табуляции ломали разбор ответа эндпоинта
            double[] embedding = currentEmbedder.embed(entry.body().replace("\t", "  "));
            if (embedding.length == 0 || !Similarity.finite(embedding)) {
                // невалидный вектор навсегда выкинул бы запись из выдачи
                log.debug("Эндпоинт вернул пустой или нечисловой вектор для {}", entry.id());
                return entry;
            }
            if (embedding.length != expectedLength) {
                // Модель эмбеддингов сменилась/поменяла размерность. Записывать
                // вектор другой длины нельзя: он не сравним с остальным
                // дневником, а query снова и снова считал бы «несовпадающий»
                // и заново эмбеддил весь дневник.
                log.debug("Вектор {} имеет длину {}, ожидалась {} — не перезаписываю",
                        entry.id(), embedding.length, expectedLength);
                return entry;
            }
            boolean anySignal = false;
            for (double value : embedding) {
                if (value != 0) {
                    anySignal = true;
                    break;
                }
            }
            if (!anySignal) {
                log.debug("Эндпоинт вернул нулевой вектор для {}", entry.id());
                return entry;
            }
            synchronized (this) {
                // пока вектор досчитывался, запись могла уйти: забрана в
                // контекст через take(), заархивирована сном (retire) или
                // вычищена reload(). Воскрешать её нельзя — put вернул бы
                // заархивированную запись в выдачу и перезаписал бы её файл
                boolean inTaken = taken.containsKey(entry.id());
                boolean inEntries = entries.containsKey(entry.id());
                if (!inTaken && !inEntries) {
                    return entry;
                }
                // метаданные могли обновиться, пока считался вектор (use/take
                // начислили опыт): берём ТЕКУЩИЕ, а не снимок до сетевого
                // вызова, иначе usageCount/score затирались бы старыми
                DiaryEntry current = inTaken ? taken.get(entry.id()) : entries.get(entry.id());
                if (current == null) return entry;
                // После reload тот же файл может содержать другой текст.
                // Вектор прежнего текста к нему не относится.
                if (!current.body().equals(entry.body())) return current;
                DiaryEntry updated = new DiaryEntry(current.id(), current.body(), embedding, current.metadata());
                write(updated);
                if (inTaken) {
                    taken.put(updated.id(), updated);
                } else {
                    entries.put(updated.id(), updated);
                }
                log.info("Досчитан вектор для записи {}", updated.id());
                return updated;
            }
        } catch (RuntimeException e) {
            log.debug("Не удалось досчитать вектор для {}: {}", entry.id(), e.getMessage());
            return entry;
        }
    }

    /**
     * Забирает запись в контекст: начисляет опыт, сохраняет на диск и убирает
     * из выдачи. Пока контекст не сброшен, та же запись повторно не всплывёт —
     * иначе она жевалась бы по кругу, занимая место.
     */
    public synchronized DiaryEntry take(Match match) {
        DiaryEntry updated = use(match);
        // Запись могли убрать, пока шёл поиск: сон сдал её в архив (retire),
        // reload() перечитал каталог. use() тогда вернул её как есть и ничего
        // не записал. Класть такую в taken нельзя: она бы «ожила» для
        // queryAll и при проверке на повтор снова считалась бы активной.
        if (!entries.containsKey(updated.id())) {
            return updated;
        }
        entries.remove(updated.id());
        // прячем из выдачи, но держим для queryAll: без этого пересказ,
        // выросший из записи, записывался бы поверх неё же
        taken.put(updated.id(), updated);
        return updated;
    }

    /**
     * Начисляет опыт и сохраняет, но оставляет запись в выдаче.
     * Так поступает поиск по запросу: там от повторов защищаются в пределах
     * одного запроса, а насовсем прятать запись незачем.
     */
    public synchronized DiaryEntry use(Match match) {
        // запись могла уйти, пока шёл поиск: заархивирована сном (retire) или
        // вычищена reload(). write() тогда СОЗДАЛ бы файл заново, и дневник
        // задвоился бы с архивной версией — поэтому проверяем наличие
        boolean inTaken = taken.containsKey(match.entry().id());
        boolean inEntries = entries.containsKey(match.entry().id());
        if (!inTaken && !inEntries) {
            return match.entry();
        }
        // Берём ТЕКУЩУЮ запись, а не снимок из выдачи: пока шёл поиск,
        // другой поток мог уже начислить использование или поправить текст.
        // Начисление поверх старого снимка теряло этот счётчик.
        DiaryEntry current = inTaken ? taken.get(match.entry().id()) : entries.get(match.entry().id());
        if (current == null) {
            return match.entry();
        }
        DiaryEntry updated = current
                .withMetadata(current.metadata().used(match.relatedness(), Instant.now().toString()));
        write(updated);
        // Запись, уже забранная в контекст через take(), обратно в выдачу не
        // возвращается: иначе поиск (#ask) снова отдавал бы её в том же
        // разговоре, а take() считал бы её новой
        if (inTaken) {
            taken.put(updated.id(), updated);
        } else {
            entries.put(updated.id(), updated);
        }
        return updated;
    }

    /** Новая запись. Идентификатор — время создания, как и у прежних. */
    public synchronized DiaryEntry save(String body, double[] embedding) {
        return save(body, embedding, 0);
    }

    /**
     * @param confidence насколько записи доверять: -1 ложь, 0 предположение,
     *                   1 установленный факт. Пересматривается во сне
     */
    public synchronized DiaryEntry save(String body, double[] embedding, double confidence) {
        // NaN/Infinity в векторе записались бы нулями и сделали бы запись
        // «похожей на всё» — это порча памяти, а не её обогащение
        if (embedding == null || embedding.length == 0 || !Similarity.finite(embedding)) {
            throw new IllegalArgumentException("Запись без вектора или с нечисловым вектором не сохраняется");
        }
        boolean anySignal = false;
        for (double value : embedding) {
            if (value != 0) {
                anySignal = true;
                break;
            }
        }
        if (!anySignal) {
            // нулевой вектор — не «нейтральный», а сломанный: cosine даёт 0,
            // и запись никогда и ни к чему не вспомнится
            throw new IllegalArgumentException("Запись с нулевым вектором не сохраняется");
        }
        if (!Double.isFinite(confidence)) {
            throw new IllegalArgumentException("Запись с нечисловой уверенностью не сохраняется");
        }
        long id = Instant.now().getEpochSecond();
        while (entries.containsKey(Long.toString(id)) || taken.containsKey(Long.toString(id))
                || Files.exists(dir.resolve(id + ".md"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            id++;
        }
        DiaryEntry entry = new DiaryEntry(String.valueOf(id), body.strip(), embedding,
                new DiaryEntry.Metadata(0, confidence, "never", 0));
        write(entry);
        entries.put(entry.id(), entry);
        return entry;
    }

    private void write(DiaryEntry entry) {
        ObjectNode meta = MAPPER.createObjectNode();
        meta.put("score", entry.metadata().score());
        meta.put("confidence", entry.metadata().confidence());
        meta.put("lastUsed", entry.metadata().lastUsed());
        meta.put("usageCount", entry.metadata().usageCount());
        ArrayNode vector = meta.putArray("embedding");
        for (double value : entry.embedding()) {
            // Округление до шести знаков превращало малые векторы в нулевые,
            // а большие компоненты насыщались до Long.MAX_VALUE.
            vector.add(value);
        }
        try {
            Files.createDirectories(dir);
            ru.rainedev.raine.storage.AtomicFiles.writeString(dir.resolve(entry.id() + ".md"),
                    SEPARATOR + "\n" + MAPPER.writeValueAsString(meta) + "\n" + SEPARATOR + "\n\n"
                            + entry.body() + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось сохранить запись " + entry.id(), e);
        }
    }
}
