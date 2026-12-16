package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ThrottleTest {

    @Test
    @Timeout(10)
    void aFewCallsGoThroughWithoutWaiting() {
        Throttle throttle = new Throttle();
        Instant start = Instant.now();

        for (int i = 0; i < 15; i++) {
            throttle.allow();
        }

        assertTrue(Duration.between(start, Instant.now()).toMillis() < 500, "редкие обращения задерживать незачем");
    }

    @Test
    @Timeout(20)
    void aBurstIsSlowedDown() {
        // Telegram блокирует аккаунты за слишком частые обращения сторонних клиентов
        Throttle throttle = new Throttle();
        Instant start = Instant.now();

        for (int i = 0; i < 41; i++) {
            throttle.allow();
        }

        assertTrue(Duration.between(start, Instant.now()).toMillis() >= 1800,
                "21-й и 41-й запросы должны открывать разные пачки");
    }

    @Test
    @Timeout(20)
    void aBurstSpreadAcrossTheIdleWindowStillPauses() throws InterruptedException {
        // Двадцать запросов, растянутых на секунду, — всё ещё пачка: двадцать
        // первый не должен проскакивать без паузы только потому, что с
        // прошлой паузы прошло больше секунды.
        Throttle throttle = new Throttle();
        for (int i = 0; i < 10; i++) {
            throttle.allow();
        }
        Thread.sleep(550);
        for (int i = 0; i < 10; i++) {
            throttle.allow();
        }
        Thread.sleep(500);
        long start = System.nanoTime();
        throttle.allow();
        long waitedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(waitedMillis >= 900,
                "21-й запрос пачки обязан подождать, даже если пачка растянулась во времени");
    }
}
