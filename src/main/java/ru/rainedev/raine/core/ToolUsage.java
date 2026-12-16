package ru.rainedev.raine.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Чем она пользовалась, а что забросила.
 * <p>
 * Без учёта модель каждый раз видит одинаковый список инструментов и
 * естественным образом дрейфует к привычным: за недели живого прогона
 * из 160+ доступных реально используются два десятка. Подарки, опросы,
 * сторис и звонки не «запрещены» — они просто выпали из привычки.
 * <p>
 * Счёт ведётся на успехе вызова ({@link Toolbox#invokeOne}) и пишется в
 * файл лениво, постранично: один вызов инструмента — это не повод
 * переписывать файл. Читатели ({@link #stale}, {@link #neverUsed}) берут
 * данные из памяти.
 */
public final class ToolUsage {

    private static final Logger log = LoggerFactory.getLogger(ToolUsage.class);

    /** Записи реже этого смысла не имеют: файл не переписывается из-за пары вызовов. */
    private static final Duration FLUSH_INTERVAL = Duration.ofMinutes(5);

    /** Как давно «давно не пользовалась»: неделя по умолчанию. */
    private static final Duration STALE_AFTER = Duration.ofDays(7);

    private static final Map<String, Long> LAST_USED = new ConcurrentHashMap<>();
    /** Все имена, что у неё вообще объявлены: пополняется при каждой сборке схемы. */
    private static final java.util.Set<String> KNOWN = ConcurrentHashMap.newKeySet();
    private static volatile Path store;
    private static volatile long lastFlush;
    /** Файл существует, но не прочитался (права, битый UTF-8, сбой ФС). Пока
     *  это так, flush() не перезаписывает его: иначе первая же запись затёрла
     *  бы всю прежнюю историю пустым списком. */
    private static volatile boolean readFailed;

    private ToolUsage() {}

    /** Куда писать историю; null — только в память процесса (тесты). */
    public static void store(Path file) {
        store = file;
        LAST_USED.clear();
        KNOWN.clear();
        lastFlush = 0;
        readFailed = false;
        load();
    }

    /** Инструмент объявлен в её наборе — участвует в «никогда не вызывавшиеся». */
    public static void known(String tool) {
        String name = normalize(tool);
        // Алиасы уведомлений (#open_notice_1 …) живут только один момент:
        // если запомнить их навсегда, блок «чем давно не пользовалась» будет
        // советовать инструмент, которого уже нет ни в одной схеме.
        if (!name.isEmpty() && !isLifecycle(name) && !isEphemeral(name)) {
            KNOWN.add(name);
        }
    }

    private static boolean isEphemeral(String name) {
        int at = name.lastIndexOf("_notice_");
        if (at < 0) {
            return false;
        }
        String suffix = name.substring(at + "_notice_".length());
        return !suffix.isEmpty() && suffix.chars().allMatch(Character::isDigit);
    }

    /** Снимок всех объявленных имён (без служебных). */
    public static java.util.Set<String> knownNames() {
        return java.util.Set.copyOf(KNOWN);
    }

    /** Успешный вызов инструмента. Технический отказ учёту не равен. */
    public static void record(String tool) {
        String name = normalize(tool);
        if (name.isEmpty()) {
            return;
        }
        LAST_USED.put(name, System.currentTimeMillis());
    }

    /** Когда инструментом пользовались в последний раз; null — ни разу. */
    public static Instant lastUsed(String tool) {
        Long at = LAST_USED.get(normalize(tool));
        return at == null ? null : Instant.ofEpochMilli(at);
    }

    /**
     * Инструменты, которыми давно не пользовались: имя → сколько прошло.
     * Только из записанных: «никогда не вызывавшиеся» знает вызывающий,
     * у которого есть полный список — для них {@link #neverUsed(java.util.Set)}.
     * Стартовые инструменты цикла (wait/pause/ask/open и прочая механика
     * обмена) не входят: это не привычка, а часть разговора.
     */
    public static Map<String, Duration> stale() {
        return stale(Instant.now());
    }

    static Map<String, Duration> stale(Instant now) {
        Map<String, Duration> out = new java.util.LinkedHashMap<>();
        long nowMs = now.toEpochMilli();
        LAST_USED.forEach((tool, at) -> {
            if (isLifecycle(tool)) {
                return;
            }
            long since = nowMs - at;
            if (since >= STALE_AFTER.toMillis()) {
                out.put(tool, Duration.ofMillis(since));
            }
        });
        return out;
    }

    /**
     * Из полного списка — те, что не вызывались ни разу за всё время учёта.
     * Нужен для ночной рефлексии: «а это вообще когда было?».
     */
    public static List<String> neverUsed(java.util.Set<String> allKnown) {
        List<String> out = new ArrayList<>();
        for (String tool : allKnown) {
            if (!isLifecycle(tool) && !LAST_USED.containsKey(tool)) {
                out.add(tool);
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static boolean isLifecycle(String tool) {
        String name = normalize(tool);
        return name.equals("wait") || name.equals("pause") || name.equals("rest")
                || name.equals("ask") || name.equals("query") || name.equals("available_tools")
                || name.equals("open") || name.equals("open_chat_by_id");
    }

    /**
     * Записывает накопленное БЕЗУСЛОВНО (остановка процесса). Обычный
     * {@link #flush()} троттлится раз в 5 минут, и последние минуты истории —
     * включая ночную рефлексию про «никогда не вызывавшиеся» — терялись при
     * каждом штатном завершении процесса.
     */
    public static synchronized void flushNow() {
        lastFlush = 0;
        flush();
    }

    /** Записывает накопленное на диск, если пора. Вызывается после вызовов. */
    public static synchronized void flush() {
        Path file = store;
        if (file == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastFlush < FLUSH_INTERVAL.toMillis()) {
            return;
        }
        if (readFailed) {
            // Один шанс перечитать: файл мог снова стать доступным. Если нет —
            // не трогаем его, история в памяти проживёт до конца процесса.
            readFailed = false;
            load();
            if (readFailed) {
                return;
            }
        }
        lastFlush = now;
        List<String> lines = new ArrayList<>();
        LAST_USED.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .forEach(entry -> lines.add(entry.getValue() + " " + entry.getKey()));
        try {
            // AtomicFiles (уникальный tmp + fsync), а не фиксированный ".tmp":
            // при недоступном ATOMIC_MOVE старый файл сохранялся, а ошибка
            // раньше глоталась на debug без следа в остальной системе
            ru.rainedev.raine.storage.AtomicFiles.writeString(file,
                    String.join("\n", lines) + "\n");
        } catch (IOException e) {
            // статистика не стоит хода: в памяти она всё равно есть. Метку
            // времени откатываем — иначе сбойная запись откладывала бы
            // следующую попытку на пять минут, хотя диск мог уже вернуться
            lastFlush = 0;
            log.debug("Не удалось сохранить историю инструментов: {}", e.getMessage());
        }
    }

    private static void load() {
        Path file = store;
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                line = line.strip();
                if (line.isEmpty()) {
                    continue;
                }
                int space = line.indexOf(' ');
                if (space <= 0) {
                    continue;
                }
                try {
                    // max, а не put: повторное чтение после сбоя не должно
                    // откатывать уже записанные в этом процессе более свежие даты
                    LAST_USED.merge(line.substring(space + 1).strip(),
                            Long.parseLong(line.substring(0, space)), Math::max);
                } catch (NumberFormatException e) {
                    // битая строка — просто теряем одну запись
                }
            }
        } catch (IOException e) {
            readFailed = true;
            log.debug("История инструментов не прочиталась: {}", e.getMessage());
        }
    }

    /** Сколько разных инструментов вызывалось хотя бы раз (для тестов и панели). */
    public static int distinctUsed() {
        return LAST_USED.size();
    }

    /** Сортированный список «дольше всего не троганных» именованных записей. */
    public static List<Map.Entry<String, Instant>> oldestFirst(int limit) {
        List<Map.Entry<String, Instant>> out = new ArrayList<>();
        LAST_USED.forEach((tool, at) -> out.add(Map.entry(tool, Instant.ofEpochMilli(at))));
        out.sort(Comparator.comparing(Map.Entry::getValue));
        if (out.size() > limit) {
            out.subList(limit, out.size()).clear();
        }
        return out;
    }

    /** Имена в нижнем регистре для стабильных сравнений. */
    static String normalize(String tool) {
        return tool == null ? "" : tool.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Готовый блок-напоминание: чем давно не пользовалась, из полного
     * списка доступного. Достаточно давно = {@code STALE_AFTER}, а «ни разу
     * за учёт» идёт в хвост. Пусто — напоминать нечего.
     * <p>
     * Только память о repertoire, ноль указаний: ни «стоит сделать», ни
     * «не сделать». Решение — всегда её.
     *
     * @param now     текущее время (для тестов)
     * @param allKnown все имена, что у неё вообще есть
     */
    public static String staleBlock(Instant now, java.util.Set<String> allKnown) {
        Map<String, Duration> stale = stale(now);
        // только то, что реально есть в нынешнем наборе: переименованный или
        // удалённый инструмент не должен вечно занимать место в напоминании
        if (allKnown != null) {
            stale.keySet().retainAll(allKnown);
        }
        List<String> never = neverUsed(allKnown == null ? java.util.Set.of() : allKnown);
        if (stale.isEmpty() && never.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        out.append("Parts of your toolkit you haven't reached for lately: ");
        boolean any = false;
        for (String tool : stale.keySet().stream().sorted().limit(8).toList()) {
            out.append(any ? ", " : "").append('#').append(tool);
            any = true;
        }
        // «ни разу за всё время учёта» — не все 150 имён, а несколько:
        // лучше разные время от времени, чем простыня каждый раз. Выбор
        // меняется раз в час, а не на каждый вызов: этот блок стоит в промпте,
        // и случайный порядок на каждом моменте сбрасывал бы кэш префикса
        // провайдера — платили бы заново за весь промпт по многу раз в день
        if (!never.isEmpty()) {
            java.util.List<String> sample = new ArrayList<>(never);
            long hour = now.getEpochSecond() / 3600;
            java.util.Collections.shuffle(sample, new java.util.Random(hour));
            for (String tool : sample.subList(0, Math.min(4, sample.size()))) {
                out.append(any ? ", " : "").append('#').append(tool);
                any = true;
            }
        }
        if (!any) {
            return "";
        }
        out.append(". Just so you know they exist — what to do with them, if anything, is yours to decide.");
        return out.toString();
    }

    /** Удобная обёртка для продакшн-вызова. */
    public static String staleBlock(java.util.Set<String> allKnown) {
        return staleBlock(Instant.now(), allKnown);
    }
}
