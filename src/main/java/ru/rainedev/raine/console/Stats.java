package ru.rainedev.raine.console;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Счётчик ответов по дням для терминального интерфейса. */
public final class Stats {

    private static final Map<LocalDate, long[]> DAYS = new ConcurrentHashMap<>();

    // record() чистит дни старше десяти, поэтому сумма по DAYS — не «всего»:
    // после десяти дней аптайма счётчик начинал уменьшаться. Храним отдельно.
    private static long allTime;

    public static synchronized void record(long chatId, boolean isGroup) {
        LocalDate today = LocalDate.now();
        DAYS.keySet().removeIf(date -> date.isBefore(today.minusDays(9)));
        DAYS.computeIfAbsent(today, ignored -> new long[2])[isGroup ? 0 : 1]++;
        allTime++;
    }

    public static synchronized long[] forDay(LocalDate date) {
        return DAYS.getOrDefault(date, new long[2]).clone();
    }

    public static synchronized long today() {
        long[] value = forDay(LocalDate.now());
        return value[0] + value[1];
    }

    public static synchronized long total() {
        return allTime;
    }

    private Stats() {}
}
