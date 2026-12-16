package ru.rainedev.raine.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Её собственный ритм, выученный из прожитых дней.
 * <p>
 * Никакого шаблона расписания здесь нет: только то, что она реально
 * делала день за днём. Если неделю подряд в девять вечера она листала
 * ленту, это уже не случайность, а её вечер. Человек так и чувствует
 * свой день: «пора залипнуть в телефон», не сверяясь с таблицей.
 * <p>
 * Считается по архивам фактов дня ({@code recent_activity-*.txt}), куда
 * каждая запись пишется с временем. Без модели: только подсчёт повторов.
 * Это наблюдение, а не правило: формулировка прямо говорит «не правило».
 */
public final class Habits {

    private static final java.util.regex.Pattern ARCHIVE_NAME =
            java.util.regex.Pattern.compile("recent_activity-\\d{4}-\\d{2}-\\d{2}\\.txt");

    private static final java.util.regex.Pattern STAMP =
            java.util.regex.Pattern.compile("(?:[01][0-9]|2[0-3]):[0-5][0-9] ");

    private static final Logger log = LoggerFactory.getLogger(Habits.class);

    /** Сколько прошлых дней смотрим: неделя — уже ритм, месяц — уже личность. */
    private static final int LOOKBACK_DAYS = 7;

    /** В скольких днях из семи действие должно повториться в тот же час. */
    private static final int MIN_DAYS = 3;

    /** Строк в блоке: больше — уже не «привычка», а отчёт. */
    private static final int MAX_HABITS = 4;

    /** Насколько близко по часу считаем «в то же время». */
    private static final int HOUR_TOLERANCE = 1;

    /** Запись архива: «HH:mm tool: что-то». */
    private record Entry(int hour, String kind) {}

    private final Path store;

    /** Архивы читаются раз в полчаса: ритм за это время не меняется. */
    private static final long CACHE_MILLIS = 30 * 60_000L;
    private volatile Map<String, int[]> cached;
    private volatile long cachedAt;

    public Habits(Path store) {
        this.store = store;
    }

    /**
     * Привычки, подходящие к текущему часу: «обычно в это время ты …».
     * Пусто — если ритма ещё не накопилось или сейчас ничего не совпадает.
     */
    public String asPrompt() {
        return asPrompt(LocalTime.now());
    }

    String asPrompt(LocalTime now) {
        Map<String, int[]> counts = tally();
        if (counts.isEmpty()) {
            return "";
        }
        int hour = now.getHour();
        List<Map.Entry<String, Integer>> matches = new ArrayList<>();
        counts.forEach((kind, daysByHour) -> {
            // считаем ДНИ, а не попадания: один вечер с действиями в 20, 21
            // и 22 часа не должен выглядеть как привычка (3 «дня»)
            java.util.BitSet days = new java.util.BitSet();
            for (int h = hour - HOUR_TOLERANCE; h <= hour + HOUR_TOLERANCE; h++) {
                days.or(java.util.BitSet.valueOf(new long[] {daysByHour[Math.floorMod(h, 24)]}));
            }
            if (days.cardinality() >= MIN_DAYS) {
                matches.add(Map.entry(kind, days.cardinality()));
            }
        });
        if (matches.isEmpty()) {
            return "";
        }
        matches.sort(Map.Entry.<String, Integer>comparingByValue().reversed());
        StringBuilder out = new StringBuilder("Around this time of day, lately, you've been: ");
        int shown = 0;
        for (var match : matches) {
            if (shown++ >= MAX_HABITS) break;
            out.append(shown == 1 ? "" : "; ").append(describe(match.getKey()));
        }
        out.append(". Not a rule — just how your days have been going.");
        return out.toString();
    }

    /** kind → по часам битовая маска дней (бит = индекс дня 0..6).
     *  Маска, а не счётчик: иначе один вечер в 20/21/22 часа давал «3 дня». */
    private Map<String, int[]> tally() {
        long now = System.currentTimeMillis();
        Map<String, int[]> cachedNow = cached;
        if (cachedNow != null && now - cachedAt < CACHE_MILLIS) {
            return cachedNow;
        }
        Map<String, int[]> counts = new HashMap<>();
        List<Path> files = archiveFiles();
        for (int dayIndex = 0; dayIndex < files.size(); dayIndex++) {
            int dayBit = 1 << dayIndex;
            java.util.Set<String> seenToday = new java.util.HashSet<>();
            for (Entry entry : read(files.get(dayIndex))) {
                // внутри одного дня одно и то же дело в один час считаем один раз:
                // десять открытий ленты за вечер — это один вечер, а не десять
                seenToday.add(entry.kind() + "@" + entry.hour());
            }
            for (String key : seenToday) {
                int at = key.lastIndexOf('@');
                String kind = key.substring(0, at);
                int hour = Integer.parseInt(key.substring(at + 1));
                counts.computeIfAbsent(kind, ignored -> new int[24])[hour] |= dayBit;
            }
        }
        cached = counts;
        cachedAt = now;
        return counts;
    }

    private List<Path> archiveFiles() {
        if (store == null || store.getParent() == null || !Files.isDirectory(store.getParent())) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(store.getParent())) {
            // Строго дата в имени: недописанный архивный tmp-файл
            // (recent_activity-2026-12-13.txt.tmp-<uuid>) иначе считался ещё
            // одним днём и мог сам набрать «привычку» из трёх дней.
            return files.filter(Habits::isDayArchive)
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .limit(LOOKBACK_DAYS)
                    .toList();
        } catch (IOException e) {
            log.debug("Архивы дней не прочитались: {}", e.getMessage());
            return List.of();
        }
    }

    private static boolean isDayArchive(Path file) {
        String name = file.getFileName().toString();
        if (!ARCHIVE_NAME.matcher(name).matches() || !Files.isRegularFile(file)) return false;
        try {
            java.time.LocalDate.parse(name.substring("recent_activity-".length(), name.length() - 4));
            return true;
        } catch (java.time.format.DateTimeParseException invalid) {
            return false;
        }
    }

    private static List<Entry> read(Path file) {
        List<Entry> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                Entry entry = parse(line);
                if (entry != null) {
                    out.add(entry);
                }
            }
        } catch (IOException e) {
            log.debug("День {} не прочитался: {}", file.getFileName(), e.getMessage());
        }
        return out;
    }

    /** «20:41 camoufox_open: https://…» → (20, "лента"). */
    static Entry parse(String line) {
        if (line == null || !STAMP.matcher(line).lookingAt()) return null;
        String kind = classify(line.substring(6).strip());
        return kind == null ? null : new Entry(Integer.parseInt(line.substring(0, 2)), kind);
    }

    /** Во что складывается действие: так привычка звучит по-человечески. */
    static String classify(String rest) {
        if (rest.startsWith("camoufox_open:") || rest.startsWith("camoufox_read:")
                || rest.startsWith("camoufox_scroll:") || rest.startsWith("camoufox_click:")
                // набор текста на сайте — тоже жизнь в браузере, а не «чат»
                || rest.startsWith("camoufox_type:") || rest.startsWith("camoufox_fill:")) {
            return "browsing";
        }
        if (rest.startsWith("send_telegram_message:") || rest.startsWith("send_silent_message:")
                || rest.startsWith("send_protected_message:")
                // отложенное сообщение, правка, пересылка — та же переписка
                || rest.startsWith("send_scheduled_message:") || rest.startsWith("edit_message_text:")
                || rest.startsWith("forward_message:")) {
            return "chatting";
        }
        // голосовой звонок: живое общение, но не переписка
        if (rest.startsWith("call_user:")) {
            return "calling people";
        }
        if (rest.startsWith("take_photo:")) {
            return "taking photos";
        }
        if (rest.startsWith("write_diary:")) {
            return "writing in your diary";
        }
        if (rest.startsWith("record_audio:")) {
            return "recording voice notes";
        }
        if (rest.startsWith("post_story:") || rest.startsWith("comment_on_post:")
                || rest.startsWith("reply_to_story:")) {
            return "posting";
        }
        return null;
    }

    private static String describe(String kind) {
        return switch (kind) {
            case "browsing" -> "browsing the web";
            case "chatting" -> "chatting with people";
            case "calling people" -> "calling people";
            case "taking photos" -> "taking photos";
            case "writing in your diary" -> "writing in your diary";
            case "recording voice notes" -> "recording voice notes";
            case "posting" -> "posting something";
            default -> kind;
        };
    }
}
