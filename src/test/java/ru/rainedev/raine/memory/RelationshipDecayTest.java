package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * Близость тает от времени, но не обнуляется.
 * <p>
 * Класс обещал «растёт от общения, падает от времени», а в коде не падала
 * вовсе: человек, с которым не разговаривали полгода, оставался «very close».
 * Настоящая дружба не стирается от месяца тишины, но и не остаётся вчерашней.
 */
class RelationshipDecayTest {

    private static final class TestClock extends Clock {
        private long millis;

        TestClock(long millis) {
            this.millis = millis;
        }

        void advance(long amount) {
            millis += amount;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
    }

    private static final long DAY = 86_400_000L;

    @Test
    void recentFriendStaysClose() {
        long now = 10 * DAY;
        assertEquals(70, Relationships.decayedIntimacy(70, now - 2 * DAY, now),
                "пара дней тишины ничего не значит");
        assertEquals(70, Relationships.decayedIntimacy(70, now - 20 * DAY, now),
                "три недели — ещё «просто были заняты»");
    }

    @Test
    void silenceErodesAcquaintance() {
        long now = 100 * DAY;
        int afterTwoMonths = Relationships.decayedIntimacy(40, now - 60 * DAY, now);
        assertTrue(afterTwoMonths < 40, "знакомство тихо тает: " + afterTwoMonths);
        assertEquals(27, afterTwoMonths, "медленно: три дня тишины на балл");
    }

    @Test
    void closeFriendshipFloorsInsteadOfVanishing() {
        long now = 365 * DAY;
        int afterYear = Relationships.decayedIntimacy(80, now - 300 * DAY, now);
        assertEquals(55, afterYear, "настоящая дружба не обнуляется от тишины");
    }

    @Test
    void neverTalkedMeansNoDecay() {
        long now = 100 * DAY;
        assertEquals(30, Relationships.decayedIntimacy(30, 0, now), "не с чем сравнивать");
    }

    @Test
    void contextShowsDecayedEstimate(@TempDir Path dir) {
        TestClock clock = new TestClock(1_000_000_000L);
        Relationships rel = new Relationships(dir.resolve("rel.json"), clock);
        rel.note(1L, "Аня", "дружим с пятого класса", "", "", 80);
        assertTrue(rel.contextFor(1L).contains("very close"), "сейчас близко");

        // полгода тишины: тот же человек, но уже не «very close»
        clock.advance(180 * DAY);
        String ctx = rel.contextFor(1L);
        assertFalse(ctx.contains("very close"), "полгода молчания — уже не так близко: " + ctx);
        assertTrue(ctx.contains("friends"), "но всё ещё не чужой: " + ctx);
    }

    @Test
    void intimacyOfIsTimeAware(@TempDir Path dir) {
        TestClock clock = new TestClock(1_000_000_000L);
        Relationships rel = new Relationships(dir.resolve("rel.json"), clock);
        rel.note(2L, "Костя", "познакомились на паре", "", "", 30);

        assertEquals(30, rel.intimacyOf(2L));
        clock.advance(90 * DAY);
        assertTrue(rel.intimacyOf(2L) < 30, "тишина снимает баллы");
        assertEquals(0, rel.intimacyOf(999L), "незнакомый — ноль");
    }
}
