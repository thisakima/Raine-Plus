package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NightSleepTest {

    private static final ZoneId MSK = ZoneId.of("Europe/Moscow");

    private static Clock at(String moment) {
        return Clock.fixed(Instant.parse(moment), MSK);
    }

    @Test
    void noPlanMeansNoScheduleAtAnyHour() {
        // без её решения плана нет в любое время: ни днём, ни в 3 часа ночи
        for (String moment : new String[] {
                "2026-07-21T12:00:00Z", "2026-07-22T00:00:00Z", "2026-07-22T08:00:00Z"}) {
            NightSleep night = new NightSleep(at(moment));
            assertTrue(night.untilMorning().isEmpty(), moment);
            assertFalse(night.hasPlan(), moment);
            assertNull(night.bedtime(), moment);
            assertNull(night.wakeTime(), moment);
        }
    }

    @Test
    void herPlanDefinesTheNight() {
        // 22:00 МСК вечера 21-го: план 23:47 → 08:12
        NightSleep night = new NightSleep(at("2026-07-21T19:00:00Z"));
        night.planFrom(LocalDateTime.of(2026, 7, 21, 23, 47),
                LocalDateTime.of(2026, 7, 22, 8, 12));

        assertTrue(night.hasPlan());
        assertEquals(LocalTime.of(23, 47), night.bedtime().toLocalTime());
        assertEquals(LocalTime.of(8, 12), night.wakeTime().toLocalTime());
        assertTrue(night.wakeTime().isAfter(night.bedtime()));
    }

    @Test
    void untilMorningOnlyInsideHerPlan() {
        // план задаём от «сейчас» каждого экземпляра: planFrom сдвигает
        // давно прошедший отбой на завтра, поэтому абсолютные даты нельзя
        // переиспользовать в разных часах — план строится от момента вопроса
        NightSleep before = new NightSleep(at("2026-07-21T19:00:00Z"));
        before.planFrom(LocalDateTime.of(2026, 7, 21, 23, 47),
                LocalDateTime.of(2026, 7, 22, 8, 12));
        assertTrue(before.untilMorning().isEmpty(), "до отбоя ночи ещё нет");

        NightSleep during = new NightSleep(at("2026-07-22T00:00:00Z")); // 03:00 МСК
        during.planFrom(LocalDateTime.of(2026, 7, 22, 2, 0),
                LocalDateTime.of(2026, 7, 22, 8, 12));
        var remaining = during.untilMorning();
        assertTrue(remaining.isPresent(), "внутри её плана ночь идёт");
        assertTrue(remaining.get().compareTo(Duration.ofHours(6)) < 0, "осталось не всю ночь: " + remaining.get());

        NightSleep after = new NightSleep(at("2026-07-22T08:00:00Z")); // 11:00 МСК
        after.planFrom(LocalDateTime.of(2026, 7, 22, 2, 0),
                LocalDateTime.of(2026, 7, 22, 8, 12));
        assertTrue(after.untilMorning().isEmpty(), "после подъёма ночь кончилась");
    }

    @Test
    void planIsStableAcrossReads() {
        NightSleep night = new NightSleep(at("2026-07-21T19:00:00Z"));
        night.planFrom(LocalDateTime.of(2026, 7, 21, 23, 47),
                LocalDateTime.of(2026, 7, 22, 8, 12));
        // сравнение геттера с самим собой ничего не проверяло
        assertEquals(LocalDateTime.of(2026, 7, 22, 8, 12), night.wakeTime());
        assertEquals(LocalDateTime.of(2026, 7, 21, 23, 47), night.bedtime());
    }

    @Test
    void countsFromTheActualInstantDuringTheRepeatedAutumnHour() {
        var clock = Clock.fixed(Instant.parse("2026-10-25T01:15:00Z"), ZoneId.of("Europe/Berlin"));
        var night = new NightSleep(clock);
        night.planFrom(LocalDateTime.of(2026, 10, 25, 1, 0), LocalDateTime.of(2026, 10, 25, 3, 0));

        assertEquals(Duration.ofMinutes(45), night.untilMorning().orElseThrow());
    }

    @Test
    void plannedNightSurvivesRestart(@TempDir java.nio.file.Path dir) {
        java.nio.file.Path store = dir.resolve("night.txt");
        var first = new NightSleep(at("2026-07-21T18:00:00Z"), store);
        first.planFrom(LocalDateTime.of(2026, 7, 21, 23, 47),
                LocalDateTime.of(2026, 7, 22, 8, 12));

        var second = new NightSleep(at("2026-07-21T19:00:00Z"), store);
        assertEquals(LocalTime.of(23, 47), second.bedtime().toLocalTime());
        assertEquals(LocalTime.of(8, 12), second.wakeTime().toLocalTime());
        assertTrue(second.hasPlan());
    }

    @Test
    void noPlanFileMeansNoPlan(@TempDir java.nio.file.Path dir) {
        var night = new NightSleep(at("2026-07-21T19:00:00Z"), dir.resolve("night.txt"));
        assertFalse(night.hasPlan(), "без её решения расписание не выдумывается");
        assertTrue(night.untilMorning().isEmpty());
    }

    @Test void restartRejectsImpossibleOrExpiredPlans(@TempDir java.nio.file.Path dir) throws Exception {
        var store = dir.resolve("night.txt");
        java.nio.file.Files.writeString(store,
                "day=2026-07-21\nbedtime=2026-07-22T09:00\nwake=2026-07-22T08:12\n");
        assertFalse(new NightSleep(at("2026-07-21T18:00:00Z"), store).hasPlan());
        // В повторяющийся осенний час локальное 02:30 уже прошло при втором 02:15.
        var clock = Clock.fixed(Instant.parse("2026-10-25T01:15:00Z"), ZoneId.of("Europe/Berlin"));
        java.nio.file.Files.writeString(store,
                "day=2026-10-24\nbedtime=2026-10-25T01:00\nwake=2026-10-25T02:30\n");
        assertFalse(new NightSleep(clock, store).hasPlan());
    }

    @Test void eveningReminderUsesOneNightAcrossMidnight() {
        var night = new NightSleep(at("2026-07-21T20:45:00Z")); // 23:45 МСК
        assertEquals(Long.MAX_VALUE, night.millisUntilBedtime(null));
        var evening = LocalDateTime.of(2026, 7, 21, 23, 40);
        var morning = LocalDateTime.of(2026, 7, 22, 8, 0);
        night.planFrom(evening, morning);
        assertEquals(0, night.millisUntilBedtime(null));
        var reminded = night.plannedFor();
        night.planFrom(evening.plusMinutes(25), morning);
        assertEquals(Duration.ofMinutes(20).toMillis(), night.millisUntilBedtime(null));
        assertEquals(Long.MAX_VALUE, night.millisUntilBedtime(reminded));
    }
}
