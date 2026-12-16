package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RestStopTest {

    @Test
    void sleepingUntilMorningDoesNotHoldUpTheShutdown() throws InterruptedException {
        // иначе остановка среди ночи ждала бы её пробуждения — то есть до утра.
        // Сон теперь только явный (#rest): maybeRest пуст, поэтому спим через restFor.
        Rest rest = new Rest(new Random(1));
        NightSleep night = new NightSleep(
                java.time.Clock.fixed(java.time.Instant.parse("2026-07-22T01:00:00Z"),
                        java.time.ZoneOffset.UTC));
        night.planFrom(java.time.LocalDateTime.of(2026, 7, 22, 0, 0),
                java.time.LocalDateTime.of(2026, 7, 23, 0, 0));
        rest.night(night);

        CountDownLatch asleep = new CountDownLatch(1);
        Thread sleeper = Thread.ofVirtual().start(() -> {
            asleep.countDown();
            rest.restFor(Duration.ofHours(8), true);
        });
        assertTrue(asleep.await(2, TimeUnit.SECONDS));
        Thread.sleep(300);

        long startedAt = System.currentTimeMillis();
        rest.stop();
        sleeper.join(Duration.ofSeconds(5));

        assertTrue(!sleeper.isAlive(), "должна проснуться на остановку");
        assertTrue(System.currentTimeMillis() - startedAt < 3000, "и почти сразу, а не по будильнику");
    }

    @Test
    void afterStopSheDoesNotLieDownAgain() {
        Rest rest = new Rest(new Random(1));
        rest.stop();

        // maybeRest пуст по дизайну: проверять надо реальный путь сна.
        Rest.Outcome outcome = rest.restFor(Duration.ofMinutes(10), false);

        assertFalse(outcome.rested(), "после остановки в сон не уходит");
        assertFalse(rest.isResting());
    }
}
