package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * План ночи — только её решение (#plan_night), а длительность сна снимается
 * в момент засыпания. Расписания по часам нет: без плана untilPlannedWake пуст.
 */
class RestNightPlanTest {

    private static NightSleep plannedNight() {
        NightSleep night = new NightSleep(java.time.Clock.systemDefaultZone());
        night.planFrom(LocalDateTime.now().minusMinutes(1),
                LocalDateTime.now().plusHours(7));
        return night;
    }

    @Test
    @Timeout(15)
    void plannedMinutesAreRecordedBeforeSleepStarts() {
        Rest rest = new Rest(new Random(1));
        rest.night(plannedNight());
        AtomicLong reported = new AtomicLong(-1);
        rest.onSlept(reported::set);

        var outcome = rest.restFor(Duration.ofSeconds(2), true);

        assertTrue(outcome.rested(), "сон должен состояться");
        assertEquals(Duration.ofSeconds(2), rest.plannedDuration(),
                "план зафиксирован до сна: " + rest.plannedDuration());
        assertTrue(reported.get() >= 0, "длительность сна сообщена: " + reported.get());
    }

    /** План не зависит от пересмотра памяти: duringNight не подключён вовсе. */
    @Test
    @Timeout(15)
    void planIsKnownWithoutConsolidationCallback() {
        Rest rest = new Rest(new Random(1));
        rest.night(plannedNight());
        assertEquals(Duration.ZERO, rest.plannedDuration(), "до сна плана нет");

        rest.restFor(Duration.ofSeconds(2), true);
        assertEquals(Duration.ofSeconds(2), rest.plannedDuration(), "после ночного сна план известен");
    }

    /** Дневная дрёма — не ночь: план ночи ею не переписывается. */
    @Test
    @Timeout(15)
    void daytimeNapDoesNotOverwriteNightPlan() {
        Rest rest = new Rest(new Random(1));
        rest.night(plannedNight());
        rest.restFor(Duration.ofSeconds(2), true);
        Duration nightPlan = rest.plannedDuration();

        rest.restFor(Duration.ofSeconds(1), false);
        assertEquals(nightPlan, rest.plannedDuration(), "дневная дрёма не трогает план ночи");
    }

    /** Без её плана расписания нет — но явный ночной сон всё равно даёт длительность. */
    @Test
    @Timeout(15)
    void nightWithoutPlanStillReportsItsLength() {
        Rest rest = new Rest(new Random(1));
        assertFalse(rest.untilPlannedWake().isPresent(), "плана нет");
        AtomicLong reported = new AtomicLong(-1);
        rest.onSlept(reported::set);

        rest.restFor(Duration.ofSeconds(2), true);

        assertEquals(Duration.ofSeconds(2), rest.plannedDuration(),
                "длительность известна даже без плана");
        assertTrue(reported.get() >= 0, "и сообщена");
    }

    /** NightSleep и Rest согласованы: untilMorning — это и есть её план. */
    @Test
    void plannedWakeMatchesHerPlan() {
        NightSleep plan = plannedNight();
        assertTrue(plan.hasPlan());
        LocalDateTime bed = plan.bedtime();
        LocalDateTime wake = plan.wakeTime();
        assertTrue(wake.isAfter(bed), "подъём позже отхода");
        assertTrue(Duration.between(bed, wake).toMinutes() > 0);
    }
}
