package ru.rainedev.raine.telegram;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Придерживает поток обращений к Telegram.
 * <p>
 * Telegram строго относится к сторонним клиентам: слишком частые запросы
 * выглядят как автоматизация и приводят к блокировке аккаунта. Пауза после
 * пачки запросов стоит секунды, потерянный аккаунт — всего.
 */
public final class Throttle {

    private static final Logger log = LoggerFactory.getLogger(Throttle.class);

    /** Столько обращений подряд ещё выглядят как живой человек. */
    private static final int BURST = 20;

    private static final Duration PAUSE = Duration.ofSeconds(1);

    private final AtomicInteger sinceLastPause = new AtomicInteger();
    /** Когда был последний запрос: по нему отличаем пачку от настоящего простоя. */
    private final AtomicLong lastRequestAt = new AtomicLong(System.nanoTime());
    private final Object lock = new Object();

    public void allow() {
        synchronized (lock) {
            long now = System.nanoTime();
            // Считаем простой от последнего запроса, а не от последней паузы.
            // Иначе двадцать запросов, растянутых на секунду, «забывались» на
            // границе окна, и следующая пачка из двадцати проходила сразу —
            // всплеск в сорок запросов подряд без единой паузы.
            if (now - lastRequestAt.get() > PAUSE.toNanos()) {
                sinceLastPause.set(0);
            }
            lastRequestAt.set(now);
            if (sinceLastPause.incrementAndGet() <= BURST) {
                return;
            }
            log.debug("Слишком часто обращаюсь к Telegram — притормаживаю");
            try {
                // пауза под локом: иначе десяток потоков просыпаются синхронно
                // и бьют в Telegram новой пачкой — ровно то, чего мы не хотим
                Thread.sleep(PAUSE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            lastRequestAt.set(System.nanoTime());
            // Запрос, который ждал этой паузы, уже занимает первое место новой пачки.
            sinceLastPause.set(1);
        }
    }
}
