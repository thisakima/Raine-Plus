package ru.rainedev.raine.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * План ночи — только её собственное решение через {@code #plan_night}.
 * <p>
 * Никакого расписания из конфига больше нет: ни окон отбоя/подъёма, ни
 * случайного выбора «около 23:00». Код не укладывает её спать сам. План —
 * пожелание, которое она озвучила вечером; {@code #rest until_morning=true}
 * спит до него, {@code #wake_up} встаёт раньше по своему решению.
 * <p>
 * Решение переживает перезапуск ({@code data/night.txt} рядом с дневником):
 * перезапуск посреди ночи не должен стирать то, что она решила вечером.
 * Старое расписание из окон в файле игнорируется — только явный план.
 */
public final class NightSleep {

    private static final Logger log = LoggerFactory.getLogger(NightSleep.class);

    private final Clock clock;
    /** Куда запоминать её план; null — только в памяти (тесты, пробы). */
    private final Path store;

    private final Object planLock = new Object();
    private LocalDate plannedFor;
    private LocalDateTime bedtime;
    private LocalDateTime wakeTime;

    /** План только из памяти/файла: без решения модели плана нет вовсе. */
    public NightSleep(Clock clock) {
        this(clock, null);
    }

    public NightSleep(Clock clock, Path store) {
        this.clock = clock;
        this.store = store;
        if (store != null) load();
    }

    /**
     * Сколько осталось до её запланированного подъёма.
     * Пусто, если плана нет, ночь ещё не началась или уже встала.
     * Никакого окна по часам: «сейчас ночь» означает «мы внутри её плана».
     */
    public Optional<Duration> untilMorning() {
        LocalDateTime bed;
        LocalDateTime wake;
        synchronized (planLock) {
            bed = bedtime;
            wake = wakeTime;
        }
        if (bed == null || wake == null) return Optional.empty();
        var now = clock.instant();
        var zone = clock.getZone();
        var startsAt = bed.atZone(zone).toInstant();
        var endsAt = wake.atZone(zone).toInstant();
        if (now.isBefore(startsAt) || !now.isBefore(endsAt)) {
            return Optional.empty();
        }
        return Optional.of(Duration.between(now, endsAt));
    }

    /** Одна ночь может начаться как до, так и после полуночи. */
    public LocalDate plannedFor() {
        synchronized (planLock) {
            return plannedFor;
        }
    }

    /** Когда показать напоминание, если до этого не случится других событий. */
    public long millisUntilBedtime(LocalDate remindedFor) {
        synchronized (planLock) {
            if (plannedFor == null || plannedFor.equals(remindedFor)) return Long.MAX_VALUE;
            var now = clock.instant();
            var zone = clock.getZone();
            if (!now.isBefore(wakeTime.atZone(zone).toInstant())) return Long.MAX_VALUE;
            return Math.max(0, Duration.between(now, bedtime.atZone(zone).toInstant()).toMillis());
        }
    }

    /** Её запланированный отбой; null — плана нет. */
    public LocalDateTime bedtime() {
        synchronized (planLock) {
            return bedtime;
        }
    }

    /** Её запланированный подъём; null — плана нет. */
    public LocalDateTime wakeTime() {
        synchronized (planLock) {
            return wakeTime;
        }
    }

    /** Есть ли у неё собственный план на эту ночь. */
    public boolean hasPlan() {
        synchronized (planLock) {
            return bedtime != null && wakeTime != null;
        }
    }

    /**
     * Её собственное решение: лечь в {@code bed} и встать в {@code wake}.
     * Запоминается на диск и переживает перезапуск.
     */
    public void planFrom(LocalDateTime bed, LocalDateTime wake) {
        if (bed == null || wake == null) return;
        LocalDateTime now = LocalDateTime.now(clock);
        if (bed.isBefore(now.minusHours(2))) {
            bed = bed.plusDays(1);
            wake = wake.plusDays(1);
        }
        if (!wake.isAfter(bed)) return;
        synchronized (planLock) {
            this.plannedFor = nightOf(bed);
            this.bedtime = bed;
            this.wakeTime = wake;
            save();
        }
        log.info("Ночь по её решению: ложится {}, встаёт {}", bed.toLocalTime().withSecond(0),
                wake.toLocalTime().withSecond(0));
    }

    /** Дата вечера, к которому относится эта ночь (отход после полуночи — вчерашний вечер). */
    private LocalDate nightOf(LocalDateTime bed) {
        LocalDate night = bed.toLocalDate();
        // после полуночи и до полудня отход принадлежит вчерашнему вечеру:
        // иначе план «00:30» выглядел бы будущим, а не сегодняшней ночью
        if (bed.toLocalTime().isBefore(java.time.LocalTime.NOON)) {
            night = night.minusDays(1);
        }
        return night;
    }

    // ── её план переживает перезапуск ──

    private void load() {
        if (!Files.isRegularFile(store)) return;
        try {
            String raw = Files.readString(store, StandardCharsets.UTF_8);
            LocalDate day = null;
            LocalDateTime bed = null;
            LocalDateTime wake = null;
            for (String line : raw.split("\n")) {
                int at = line.indexOf('=');
                if (at < 0) continue;
                String key = line.substring(0, at).strip();
                String value = line.substring(at + 1).strip();
                try {
                    switch (key) {
                        case "day" -> day = LocalDate.parse(value);
                        case "bedtime" -> bed = LocalDateTime.parse(value);
                        case "wake" -> wake = LocalDateTime.parse(value);
                        default -> { }
                    }
                } catch (DateTimeParseException e) {
                    log.debug("Строка плана ночи не разобралась: {}", line);
                }
            }
            if (day != null && bed != null && wake != null) {
                // План прошлой ночи не восстанавливаем: иначе hasPlan() и лог
                // старта рассказывают о ночи, которая уже закончилась.
                var zone = clock.getZone();
                var endsAt = wake.atZone(zone).toInstant();
                if (!endsAt.isAfter(bed.atZone(zone).toInstant()) || !endsAt.isAfter(clock.instant())) {
                    log.info("План прошлой ночи уже истёк (встать должна была в {}) — не восстанавливаю",
                            wake.toLocalTime().withSecond(0));
                    return;
                }
                plannedFor = nightOf(bed);
                bedtime = bed;
                wakeTime = wake;
                log.info("Ночь помнится с прошлого запуска: ложится {}, встаёт {}",
                        bed.toLocalTime().withSecond(0), wake.toLocalTime().withSecond(0));
            }
        } catch (IOException e) {
            log.debug("План ночи не прочитался: {}", e.getMessage());
        }
    }

    private void save() {
        if (store == null || plannedFor == null || bedtime == null || wakeTime == null) return;
        try {
            Path parent = store.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            ru.rainedev.raine.storage.AtomicFiles.writeString(store, "day=" + plannedFor + "\n"
                    + "bedtime=" + bedtime + "\n"
                    + "wake=" + wakeTime + "\n");
        } catch (IOException e) {
            log.debug("План ночи не сохранился: {}", e.getMessage());
        }
    }
}
