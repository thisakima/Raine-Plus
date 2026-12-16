package ru.rainedev.raine.memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Отложенные ответы: она пообещала написать позже («щас», «на паре, потом
 * напишу», «через минуту») — и реально возвращается.
 * <p>
 * Явный промежуток времени в обещании имеет приоритет над обычной задержкой.
 * <p>
 * Хранится в памяти и дублируется в файл, чтобы пережить перезапуск.
 */
public final class DeferredReplies {

    private static final Logger log = LoggerFactory.getLogger(DeferredReplies.class);

    private static final String FORMAT = "# confirmed-v2";
    private static final java.util.regex.Pattern PROMISE = java.util.regex.Pattern.compile(
            "(?iuU)\\b(?:напишу|отвечу|расскажу|скину|пришлю|вернусь|гляну|посмотрю|проверю|"
                    + "уточню|найду|погуглю|поищу|разберусь)\\b");
    private static final java.util.regex.Pattern LATER = java.util.regex.Pattern.compile(
            "(?iuU)\\b(?:потом|позже|скоро|ща|щас|сейчас|вечером|завтра|после"
                    + "|через\\s+несколько\\s+(?:минут|часов|дней|недель))\\b");
    private static final java.util.regex.Pattern TOMORROW = java.util.regex.Pattern.compile("(?iuU)\\bзавтра\\b");
    private static final java.util.regex.Pattern EVENING = java.util.regex.Pattern.compile("(?iuU)\\bвечером\\b");
    private static final String MINUTES = "м(?:ин(?:ут(?:у|ы|а)?)?)?";
    private static final Map<String, Integer> AMOUNTS = Map.ofEntries(
            Map.entry("один", 1), Map.entry("одну", 1), Map.entry("два", 2), Map.entry("две", 2),
            Map.entry("пару", 2), Map.entry("три", 3), Map.entry("четыре", 4), Map.entry("пять", 5),
            Map.entry("шесть", 6), Map.entry("семь", 7), Map.entry("восемь", 8), Map.entry("девять", 9),
            Map.entry("десять", 10), Map.entry("пятнадцать", 15), Map.entry("двадцать", 20),
            Map.entry("тридцать", 30), Map.entry("сорок", 40), Map.entry("пятьдесят", 50));
    private static final java.util.regex.Pattern INTERVAL = java.util.regex.Pattern.compile(
            "(?iuU)\\bчерез\\s+(?:(?<amount>[0-9]{1,6}(?:[.,][0-9]{1,3})?|"
                    + String.join("|", AMOUNTS.keySet()) + ")\\s*"
                    + "(?<unit>ч(?:ас(?:а|ов)?)?|" + MINUTES + "|день|дня|дней|недел(?:ю|и|ь))"
                    + "|(?<single>час|минуту|полчаса|день|неделю|полтора\\s+часа))"
                    + "(?:(?<=ч|час|часа|часов)\\s*(?:и\\s+)?(?<extra>[0-9]{1,2})\\s*" + MINUTES + ")?\\b");
    private static final java.util.regex.Pattern NEGATED = java.util.regex.Pattern.compile(
            "(?isU).*\\bне\\s+(?:напишу|отвечу|расскажу|скину|пришлю|вернусь|гляну|посмотрю|"
                    + "проверю|уточню|найду|погуглю|поищу|разберусь)\\b.*");
    private final Path file;
    private final java.time.Clock clock;
    private final Map<Long, Entry> deferred = new ConcurrentHashMap<>();

    public record Entry(long chatId, String title, long atMillis, String trigger, boolean reminded,
                        long dueAt) {}

    public DeferredReplies(Path file) {
        this(file, java.time.Clock.systemDefaultZone());
    }

    DeferredReplies(Path file, java.time.Clock clock) {
        this.file = file;
        this.clock = clock;
        load();
    }

    /**
     * Проверяет последнее отправленное сообщение на признаки отложенного
     * ответа. Если находит — запоминает чат и время, чтобы позже
     * напомнить ей вернуться.
     */
    public void checkLastSent(long chatId, String title, String text) {
        checkLastSent(chatId, title, text, 0);
    }

    /** Подтверждение может прийти заметно позже самого сообщения. */
    public synchronized void checkLastSent(long chatId, String title, String text, int sentSeconds) {
        if (text == null || text.isBlank()) {
            return;
        }
        String low = text.toLowerCase(java.util.Locale.ROOT).strip();
        // Звёздочка в начале — правка/разметка того же обещания («*расскажу»),
        // а не новое сообщение: состояние напоминания она не меняет вообще,
        // иначе исправленная опечатка перевзводила уже отработавшее.
        if (low.startsWith("*")) {
            return;
        }
        boolean isDeferred = PROMISE.matcher(low).find()
                && (LATER.matcher(low).find() || INTERVAL.matcher(low).find())
                && !NEGATED.matcher(low).matches();
        if (!isDeferred) {
            // обычное сообщение снимает только обещание из текста (dueAt == 0)
            // и уже отработавшее напоминание: явное «вернусь через 2 часа»
            // не должно стираться любым случайным сообщением в тот же чат.
            Entry existing = deferred.get(chatId);
            if (existing != null && (existing.dueAt() == 0 || existing.reminded())) {
                done(chatId);
            }
            return;
        }
        // Повторное обещание не заводит новую цепочку: иначе она напоминала
        // бы об одном и том же бесконечно. Отработавшее напоминание закрывает
        // обычное (не-обещание) сообщение выше — после него новое обещание
        // возможно; само по себе повторное обещание цепочку не перевзводит.
        if (deferred.containsKey(chatId)) {
            return;
        }
        deferred.put(chatId, new Entry(chatId,
                title == null ? "" : title,
                sentSeconds > 0 ? sentSeconds * 1000L : clock.millis(),
                text.strip(), false, 0));
        persist();
        log.info("Отложенный ответ запомнен для чата {}: {}", title, low);
    }

    /**
     * Собеседник написал — значит контекст изменился, отложенный ответ
     * больше не нужен (она ответит в рамках нового разговора).
     */
    public void cancelIfAnswered(long chatId) {
        cancelIfAnswered(chatId, 0);
    }

    public synchronized void cancelIfAnswered(long chatId, long sentSeconds) {
        Entry entry = deferred.get(chatId);
        if (entry == null || sentSeconds > 0 && sentSeconds < entry.atMillis() / 1000) return;
        done(chatId);
    }

    /**
     * Явное отложенное возвращение: она прочитала сообщение, но не ответила
     * сейчас («оставила на прочитанном»), или сама отложила разговор.
     * В отличие от обещания из текста, здесь момент возврата задан точно:
     * запись станет «к делу» только когда время придёт.
     *
     * @param reason      короткая заметка для себя, зачем возвращаться
     * @param delayMillis через сколько вернуться (0 — можно и сразу)
     */
    public synchronized void defer(long chatId, String title, String reason, long delayMillis) {
        long now = clock.millis();
        deferred.put(chatId, new Entry(chatId,
                title == null ? "" : title,
                now,
                reason == null ? "" : reason,
                false,
                now + Math.max(0L, delayMillis)));
        persist();
        log.info("Отложенное возвращение в чат {} через {} мин: {}", title, delayMillis / 60_000, reason);
    }

    /**
     * Записи, которым пора возвращаться: прошло достаточно времени,
     * чтобы «щас» стало реальным действием, а не мгновенной реакцией.
     * Явные возвраты ({@link #defer}) созревают строго к своему моменту,
     * обещания из текста учитывают указанный срок и обычную задержку.
     *
     * @param minAgeMillis минимальный возраст записи (обычно 20-90 мин)
     */
    public synchronized List<Entry> due(long minAgeMillis) {
        long now = clock.millis();
        List<Entry> result = new ArrayList<>();
        for (Entry e : deferred.values()) {
            if (e.reminded()) continue;
            if (now >= deadline(e, minAgeMillis)) {
                result.add(e);
            }
        }
        result.sort((a, b) -> Long.compare(a.atMillis(), b.atMillis()));
        List<Entry> shown = result.stream().limit(3).toList();
        for (Entry e : shown) {
            deferred.put(e.chatId(), new Entry(e.chatId(), e.title(), e.atMillis(), e.trigger(), true, e.dueAt()));
        }
        if (!shown.isEmpty()) persist();
        return shown;
    }

    // Одинаковый срок для планировщика и выдачи. У обещания из текста dueAt
    // остаётся нулём, чтобы продолжение разговора по-прежнему закрывало его.
    private long deadline(Entry entry, long minAgeMillis) {
        if (entry.dueAt() > 0) return entry.dueAt();
        var match = INTERVAL.matcher(entry.trigger());
        if (!match.find()) {
            long ordinary = entry.atMillis() + minAgeMillis;
            boolean tomorrow = TOMORROW.matcher(entry.trigger()).find();
            boolean evening = EVENING.matcher(entry.trigger()).find();
            if (!tomorrow && !evening) return ordinary;
            // Нижняя граница по местному времени отправки, как в Surroundings.partOfDay.
            var date = java.time.Instant.ofEpochMilli(entry.atMillis()).atZone(clock.getZone()).toLocalDate();
            if (tomorrow) date = date.plusDays(1);
            long earliest = date.atTime(evening ? 17 : 5, 0).atZone(clock.getZone()).toInstant().toEpochMilli();
            return Math.max(ordinary, earliest);
        }
        long delay;
        if (match.group("amount") != null) {
            String amount = match.group("amount").toLowerCase(java.util.Locale.ROOT);
            long unitMinutes = switch (Character.toLowerCase(match.group("unit").charAt(0))) {
                case 'н' -> 7 * 1440L;
                case 'д' -> 1440L;
                case 'ч' -> 60L;
                default -> 1L;
            };
            var number = AMOUNTS.containsKey(amount)
                    ? java.math.BigDecimal.valueOf(AMOUNTS.get(amount))
                    : new java.math.BigDecimal(amount.replace(',', '.'));
            delay = number.multiply(java.math.BigDecimal.valueOf(unitMinutes * 60_000L)).longValueExact();
        } else {
            delay = 60_000L * switch (match.group("single").toLowerCase(java.util.Locale.ROOT)) {
                case "час" -> 60;
                case "полчаса" -> 30;
                case "день" -> 1440;
                case "неделю" -> 7 * 1440;
                case "минуту" -> 1;
                default -> 90; // полтора часа
            };
        }
        if (match.group("extra") != null) delay += Integer.parseInt(match.group("extra")) * 60_000L;
        return entry.atMillis() + (delay == 0 ? minAgeMillis : delay);
    }

    /** Time until the next reminder, without marking it as shown. */
    public synchronized long millisUntilNext(long minAgeMillis) {
        long now = clock.millis();
        return deferred.values().stream().filter(e -> !e.reminded())
                .mapToLong(e -> Math.max(0, deadline(e, minAgeMillis) - now))
                .min().orElse(Long.MAX_VALUE);
    }

    /** Убирает запись после того, как она была обработана. */
    public synchronized void done(long chatId) {
        if (deferred.remove(chatId) != null) {
            persist();
        }
    }

    synchronized boolean isCurrent(long chatId, long atMillis) {
        Entry entry = deferred.get(chatId);
        return entry != null && entry.reminded() && entry.atMillis() == atMillis;
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            // Unverified promises from older versions must not trigger new messages.
            if (lines.isEmpty() || !FORMAT.equals(lines.getFirst())) return;
            for (String line : lines.subList(1, lines.size())) {
                String[] parts = line.split("\\|", 6);
                if (parts.length < 5) continue;
                try {
                    long chatId = Long.parseLong(parts[0]);
                    long at = Long.parseLong(parts[2]);
                    long dueAt = parts.length >= 6 ? Long.parseLong(parts[5]) : 0;
                    deferred.put(chatId, new Entry(chatId, parts[1], at, parts[4],
                            Boolean.parseBoolean(parts[3]), dueAt));
                } catch (NumberFormatException ignored) { }
            }
            if (!deferred.isEmpty()) {
                log.info("Загружено отложенных ответов: {}", deferred.size());
            }
        } catch (IOException e) {
            log.warn("Не удалось прочитать {}: {}", file, e.getMessage());
        }
    }

    private void persist() {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            StringBuilder out = new StringBuilder(FORMAT).append('\n');
            for (Entry e : deferred.values()) {
                out.append(e.chatId()).append('|')
                        // и \r: readLine считает его границей строки, и запись
                        // с CR разваливалась на две при следующем чтении
                        .append(e.title().replace("|", "_").replace("\n", " ").replace("\r", " ")).append('|')
                        .append(e.atMillis()).append('|').append(e.reminded()).append('|')
                        .append(e.trigger().replace("|", "_").replace("\n", " ").replace("\r", " "))
                        .append('|').append(e.dueAt()).append('\n');
            }
            ru.rainedev.raine.storage.AtomicFiles.writeString(file, out.toString());
        } catch (IOException e) {
            log.warn("Не удалось сохранить отложенные ответы: {}", e.getMessage());
        }
    }
}
