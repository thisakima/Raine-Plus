package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Она не дуется. Холодность — минуты, причина ссоры забывается сразу:
 * вспыхнула, высказалась, отпустила и дальше общается как ни в чём.
 * Долгая обида в её характере не живёт — это была механика куклы.
 */
class RelationshipGrudgeTest {

    /** Часы, которые можно двигать вручную. */
    private static final class TestClock extends Clock {
        private long millis;

        TestClock(long millis) {
            this.millis = millis;
        }

        public void advance(long amount) {
            millis += amount;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
    }

    @Test
    void shortReasonDoesNotEraseUnrelatedNotes(@TempDir Path dir) {
        var clock = new TestClock(1_000_000);
        var rel = new Relationships(dir.resolve("rel.json"), clock);
        for (long id : new long[]{1, 2}) {
            rel.note(id, "Миша", "любит шоколад", "");
            rel.note(id, "Миша", "ок", "cold");
        }
        rel.note(1, "Миша", "всё ок", "warm");
        clock.advance(20 * 60_000L);
        assertTrue(rel.contextFor(1).contains("любит шоколад"));
        assertTrue(rel.contextFor(1).contains("всё ок"));
        assertTrue(rel.contextFor(2).contains("любит шоколад"));
    }

    @Test
    void newTensionAndGroupNotesDoNotRepeatOutdatedContext(@TempDir Path dir) {
        var rel = new Relationships(dir.resolve("rel.json"), new TestClock(1_000_000));
        rel.note(1, "Миша", "раньше жил в Казани", "");
        rel.note(1, "Миша", "переехал", "");
        rel.note(1, "Миша", "теперь живет в Москве", "");
        rel.note(1, "Миша", "поссорились в игре", "cold");
        rel.note(1, "Миша", "", "cold");
        assertFalse(rel.contextFor(1).contains("поссорились в игре"));
        String group = rel.groupContextFor(java.util.List.of(1L), 0);
        assertTrue(group.contains("переехал") && group.contains("в Москве"));
        assertFalse(group.contains("в Казани"));
    }

    @Test
    void recentTensionDoesNotPrescribeAReaction(@TempDir Path dir) {
        TestClock clock = new TestClock(1_000_000);
        Relationships rel = new Relationships(dir.resolve("rel.json"), clock);
        rel.note(1L, "Миша", "шутил про мою семью и не остановился", "cold", "male");

        String ctx = rel.contextFor(1L);
        assertTrue(ctx.contains("Recent tension recorded"), ctx);
        assertFalse(ctx.contains("joke back"), ctx);
        assertFalse(ctx.contains("snapped at them"), ctx);
        String group = rel.groupContextFor(java.util.List.of(1L), 0);
        assertTrue(group.contains("recent tension recorded"), group);
        assertFalse(group.contains("currently cold"), group);
        assertTrue(ctx.contains("шутил про мою семью"), "что именно задело — она ещё помнит: " + ctx);
    }

    @Test
    void justAfterTheColdEndsTheQuarrelIsNotPretendedAway(@TempDir Path dir) {
        // Причина ещё видна как прошлая запись, без указаний о том, как отвечать.
        TestClock clock = new TestClock(1_000_000);
        Relationships rel = new Relationships(dir.resolve("rel.json"), clock);
        rel.note(1L, "Миша", "шутил про мою семью", "cold", "male");

        clock.advance(11 * 60_000L);   // холодность (10 мин) прошла, окно после неё — нет
        String ctx = rel.contextFor(1L);
        assertFalse(ctx.contains("snapped at them"), "холодность уже прошла: " + ctx);
        assertTrue(ctx.contains("Earlier tension"), ctx);
        assertTrue(ctx.contains("шутил про мою семью"), "причина ещё видна: " + ctx);
        assertFalse(ctx.contains("Recent tension recorded"), ctx);
    }

    @Test
    void afterCoolingOffTheGrudgeIsForgotten(@TempDir Path dir) {
        TestClock clock = new TestClock(1_000_000);
        Relationships rel = new Relationships(dir.resolve("rel.json"), clock);
        rel.note(1L, "Миша", "шутил про мою семью", "cold", "male");

        clock.advance(20 * 60_000L);   // холодность (10 мин) уже прошла, окно после неё — тоже
        String ctx = rel.contextFor(1L);
        assertFalse(ctx.contains("snapped at them"), "уже не холодна: " + ctx);
        assertFalse(ctx.contains("Earlier tension"), "остывшая ссора не всплывает: " + ctx);
        assertFalse(ctx.contains("шутил про мою семью"), "причина забыта: " + ctx);
    }

    @Test
    void afterAFewDaysSheLetsItGo(@TempDir Path dir) {
        TestClock clock = new TestClock(1_000_000);
        Relationships rel = new Relationships(dir.resolve("rel.json"), clock);
        rel.note(1L, "Миша", "шутил про мою семью", "cold", "male");

        clock.advance(20 * 60_000L + 73 * 3600_000L);
        String ctx = rel.contextFor(1L);
        assertFalse(ctx.contains("Earlier tension"), ctx);
        assertFalse(ctx.contains("шутил про мою семью"), ctx);
    }

    @Test
    void makingUpClosesTheGrudge(@TempDir Path dir) {
        TestClock clock = new TestClock(1_000_000);
        Relationships rel = new Relationships(dir.resolve("rel.json"), clock);
        rel.note(1L, "Миша", "шутил про мою семью", "cold", "male");
        clock.advance(20 * 60_000L);

        rel.note(1L, "Миша", "извинился, поговорили нормально", "warm", "");
        String ctx = rel.contextFor(1L);
        assertFalse(ctx.contains("Earlier tension"), "помирились — старое не всплывает: " + ctx);
        assertFalse(ctx.contains("шутил про мою семью"), ctx);
    }

    @Test
    void grudgeDoesNotSurviveRestart(@TempDir Path dir) {
        TestClock clock = new TestClock(1_000_000);
        Path file = dir.resolve("rel.json");
        Relationships first = new Relationships(file, clock);
        first.note(1L, "Миша", "нагрубил мне", "cold", "male");
        // запись отношений отложенная: тесту нужен файл СРАЗУ, а не через 10 с
        first.flushNow();

        clock.advance(20 * 60_000L);
        Relationships reloaded = new Relationships(file, clock);
        assertFalse(reloaded.contextFor(1L).contains("нагрубил мне"),
                "старая ссора не воскресает после перезапуска");
    }

    /** Запись отношений отложенная (раз в 10 с); в тестах её форсируют flushNow(). */
}
