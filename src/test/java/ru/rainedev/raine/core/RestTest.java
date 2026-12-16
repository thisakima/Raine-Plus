package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class RestTest {

    /** Позволяет задать, выпадет ли отдых и насколько длинный. */
    private record FixedRandom(double chance, int minutes) implements RandomGenerator {
        @Override
        public double nextDouble() {
            return chance;
        }

        @Override
        public int nextInt(int bound) {
            return Math.min(minutes, bound - 1);
        }

        @Override
        public long nextLong() {
            return 0;
        }
    }

    @Test
    @Timeout(5)
    void usuallyDoesNotRest() {
        Rest rest = new Rest(new FixedRandom(0.9, 0));

        rest.maybeRest();

        assertFalse(rest.isResting());
    }

    @Test
    @Timeout(10)
    void messageBringsHerBack() throws Exception {
        // дневная дрёма (не ночь): пришедшее сообщение поднимает почти сразу.
        // maybeRest больше не уходит сам — отдых только явный restFor.
        Rest rest = new Rest(new FixedRandom(0.0, 100));

        Thread resting = Thread.ofVirtual().start(
                () -> rest.restFor(Duration.ofMinutes(100), false));
        Instant start = Instant.now();
        while (!rest.isResting() && Duration.between(start, Instant.now()).toSeconds() < 3) {
            Thread.sleep(10);
        }
        assertTrue(rest.isResting(), "должна была отойти");

        rest.wakeUp();
        resting.join(Duration.ofSeconds(5));

        assertFalse(resting.isAlive(), "сообщение обязано будить, а не ждать конца отдыха");
        assertFalse(rest.isResting());
    }

    @Test
    @Timeout(5)
    void wakeUpBeforeRestingIsNotLost() {
        // Проверяется на настоящем отдыхе (restFor): maybeRest теперь пуст,
        // и через него это свойство уже не проверить — тест проходил бы всегда
        Rest rest = new Rest(new FixedRandom(0.0, 0));
        rest.wakeUp();

        var outcome = rest.restFor(Duration.ofMinutes(100), false);

        assertFalse(outcome.rested(), "если её только что позвали, отдых не начинается");
        assertFalse(rest.isResting(), "и спит она после этого недолго");
    }

    /** Стара́ будилка не отменяет отдых: она относится к другому сообщению. */
    @Test
    @Timeout(5)
    void staleWakeUpDoesNotCancelRest() throws Exception {
        Rest rest = new Rest(new FixedRandom(0.0, 0));
        rest.wakeUpNow();
        // прижать метку времени будилки в прошлое: сам флаг при этом стоит
        java.lang.reflect.Field at = Rest.class.getDeclaredField("awokenAt");
        at.setAccessible(true);
        at.setLong(rest, System.currentTimeMillis() - 60_000L);

        Thread resting = Thread.ofVirtual().start(() -> rest.restFor(Duration.ofMinutes(100), false));
        try {
            long deadline = System.currentTimeMillis() + 3000;
            while (!rest.isResting() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(rest.isResting(), "просроченная будилка отдых не отменяет");
        } finally {
            rest.stop();
            resting.join(Duration.ofSeconds(5));
        }
        assertFalse(resting.isAlive());
    }

    /**
     * Ночной сон сообщение от человека не прерывает: накопившееся читается
     * после планового подъёма. Будят её только сама (#wake_up — wakeUpByChoice),
     * звонок (wakeUpNow) или остановка.
     */
    @Test
    @Timeout(10)
    void messageDoesNotBreakNightSleep() throws Exception {
        Rest rest = new Rest(new FixedRandom(0.0, 100));

        Thread sleeping = Thread.ofVirtual().start(() -> rest.restFor(Duration.ofSeconds(4), true));
        Instant start = Instant.now();
        while (!rest.isResting() && Duration.between(start, Instant.now()).toSeconds() < 3) {
            Thread.sleep(10);
        }
        assertTrue(rest.isResting(), "ночной сон должен начаться");

        rest.wakeUp();          // сообщение от человека
        sleeping.join(Duration.ofSeconds(2));
        assertTrue(rest.isResting(), "сообщение не должно прерывать ночной сон");

        rest.wakeUpNow();       // звонок или кнопка оператора
        sleeping.join(Duration.ofSeconds(5));
        assertFalse(resting(sleeping), "wakeUpNow будит и ночью");
        assertFalse(rest.isResting());
    }

    /**
     * «Спать до утра» из панели — ночь по смыслу: сообщение не будит.
     * Раньше этот путь шёл как дневная дрёма (night=false), и любой, кто
     * написал, поднимал её посреди ночи.
     */
    @Test
    @Timeout(10)
    void panelNightSleepIgnoresMessages() throws Exception {
        Rest rest = new Rest(new FixedRandom(0.0, 100));

        Thread sleeping = Thread.ofVirtual().start(
                () -> rest.restFor(Duration.ofSeconds(4), true, false));
        Instant start = Instant.now();
        while (!rest.isResting() && Duration.between(start, Instant.now()).toSeconds() < 3) {
            Thread.sleep(10);
        }
        assertTrue(rest.isResting(), "сон из панели должен начаться");

        rest.wakeUp();          // сообщение от человека
        sleeping.join(Duration.ofSeconds(2));
        assertTrue(rest.isResting(), "сообщение не должно прерывать сон до утра");

        rest.wakeUpNow();
        sleeping.join(Duration.ofSeconds(5));
        assertFalse(rest.isResting(), "явная будилка работает");
    }

    private static boolean resting(Thread t) {
        return t.isAlive();
    }

    /**
     * Повторный вызов сна поверх идущего (кнопка панели) не должен съедать
     * будилку настоящего сна: иначе сообщение не разбудило бы её до конца дрёмы.
     */
    @Test
    @Timeout(10)
    void secondSleepDoesNotSwallowWakeUp() throws Exception {
        Rest rest = new Rest(new FixedRandom(0.0, 100));

        Thread resting = Thread.ofVirtual().start(
                () -> rest.restFor(Duration.ofMinutes(100), false));
        Instant start = Instant.now();
        while (!rest.isResting() && Duration.between(start, Instant.now()).toSeconds() < 3) {
            Thread.sleep(10);
        }
        assertTrue(rest.isResting(), "первый сон должен начаться");

        // пришло сообщение: будилка выставлена для идущего сна
        rest.wakeUp();
        // и в тот же момент панель просит ещё поспать: отказ не должен
        // потреблять будилку (старый код её съедал — сон тянулся бы до конца)
        var outcome = rest.restFor(Duration.ofMinutes(100), false);
        assertFalse(outcome.rested(), "второй сон не начинается");

        resting.join(Duration.ofSeconds(5));

        assertFalse(resting.isAlive(), "будилка не должна быть съедена повторным вызовом");
        assertFalse(rest.isResting());
    }
}
