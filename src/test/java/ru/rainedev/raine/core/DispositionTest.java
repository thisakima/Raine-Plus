package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/**
 * Внутренняя погода: каприз, скука, стыд, тревога.
 * <p>
 * Проверяется главное свойство — состояние живёт само и реагирует на события,
 * но не превращается в приказ: пока величина мала, о ней молчат, иначе промпт
 * каждый момент сообщал бы «тебе скучно» и модель отвечала бы одинаково.
 */
class DispositionTest {

    /** Часы, которые можно двигать: затухание проверяется без ожидания. */
    private static final class MovableClock extends Clock {
        private Instant now;

        MovableClock(Instant start) {
            this.now = start;
        }

        void advance(java.time.Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static MovableClock clockAt(int hour) {
        return new MovableClock(Instant.parse("2026-12-06T00:00:00Z")
                .plus(java.time.Duration.ofHours(hour)));
    }

    private static Disposition at(RandomGenerator random, MovableClock clock) {
        return new Disposition(random, clock);
    }

    @Test
    void freshDispositionIsQuiet() {
        // днём внутри ровно: промпт не должен начинаться с «тебе скучно»
        Disposition quiet = at(RandomGenerator.getDefault(), clockAt(14));

        assertTrue(quiet.asPromptSuffix().isBlank(),
                "ровное состояние не описывается: " + quiet.asPromptSuffix());
        assertEquals("", quiet.label());
    }

    @Test
    void boredomGrowsInIdlenessAndFadesWithActivity() {
        Disposition d = at(RandomGenerator.getDefault(), clockAt(14));
        for (int i = 0; i < 6; i++) {
            d.idle();
        }
        assertTrue(d.boredom() > 0.45, "безделье копит скуку: " + d.boredom());
        assertTrue(d.asPromptSuffix().contains("bored"), d.asPromptSuffix());

        for (int i = 0; i < 4; i++) {
            d.busy();
        }
        assertTrue(d.boredom() < 0.45, "занятость её вытесняет: " + d.boredom());
    }

    @Test
    void shameAppearsAfterASlipAndFades() {
        MovableClock clock = clockAt(14);
        Disposition d = at(RandomGenerator.getDefault(), clock);

        d.embarrassed();
        assertTrue(d.shame() > 0.45, "после ляпа неловко: " + d.shame());
        assertTrue(d.asPromptSuffix().contains("embarrassed"), d.asPromptSuffix());

        // неловкость проходит быстрее обиды, но не мгновенно
        clock.advance(java.time.Duration.ofMinutes(50));
        assertTrue(d.shame() < 0.45, "стыд затухает: " + d.shame());
    }

    @Test
    void anxietyRisesWhenIgnoredAndDropsWhenAnswered() {
        Disposition d = at(RandomGenerator.getDefault(), clockAt(14));

        d.ignored();
        double afterSilence = d.anxiety();
        assertTrue(afterSilence > 0.2, "молчание задевает: " + afterSilence);

        d.answered();
        assertTrue(d.anxiety() < afterSilence, "ответ успокаивает");
    }

    @Test
    void anxietyDoesNotFollowTheClock() {
        // фона по часу больше нет: тревогу двигают события, а не «3 часа ночи»
        Disposition night = at(RandomGenerator.getDefault(), clockAt(3));
        Disposition day = at(RandomGenerator.getDefault(), clockAt(14));

        assertEquals(day.anxiety(), night.anxiety(), 1e-9,
                "час не двигает тревогу: " + night.anxiety() + " vs " + day.anxiety());
    }

    @Test
    void moodIsNotAnInstruction() {
        Disposition d = at(RandomGenerator.getDefault(), clockAt(14));
        for (int i = 0; i < 8; i++) {
            d.idle();
        }

        String prompt = d.asPromptSuffix();
        assertTrue(prompt.contains("<inside_you>"), prompt);
        // факт о состоянии, а не приказ: иначе это уже не характер, а расписание
        assertTrue(prompt.contains("Let the person and what happened lead the reply"), prompt);
        assertFalse(prompt.contains("you must"), prompt);
    }

    @Test
    void strongestNoticedMoodIsNamedForThePanel() {
        Disposition d = at(RandomGenerator.getDefault(), clockAt(14));
        d.embarrassed();
        d.embarrassed();
        d.embarrassed();

        assertTrue(d.label().contains("неловко"), d.label());
    }

    @Test
    void valuesStayWithinRange() {
        Disposition d = at(RandomGenerator.getDefault(), clockAt(2));
        for (int i = 0; i < 50; i++) {
            d.idle();
            d.ignored();
        }
        assertTrue(d.boredom() <= 1.0 && d.caprice() <= 1.0 && d.anxiety() <= 1.0,
                "величины не выходят за 1");
        for (int i = 0; i < 50; i++) {
            d.busy();
            d.answered();
        }
        assertTrue(d.boredom() >= 0.0 && d.caprice() >= 0.0 && d.anxiety() >= 0.0,
                "и не уходят ниже нуля");
    }

    @Test
    void idleAndBusyDoNotLeakIntoUnrelatedChannels() {
        // стыд не должен расти от безделья: это реакция на свою ошибку
        Disposition d = at(RandomGenerator.getDefault(), clockAt(14));
        double shameBefore = d.shame();
        d.idle();
        d.idle();
        assertEquals(shameBefore, d.shame(), 1e-9, "безделье не делает неловко");
    }

    @Test
    void baselineDoesNotDependOnLocalTime() {
        // фон больше не зависит от часа (ни Mood, ни Disposition):
        // каприз и тревога одинаковы в 3 ночи и в 14 дня без событий
        Disposition afternoon = at(RandomGenerator.getDefault(), clockAt(14));
        Disposition night = at(RandomGenerator.getDefault(), clockAt(3));

        assertEquals(0.0, afternoon.shame(), 1e-9);
        assertEquals(afternoon.anxiety(), night.anxiety(), 1e-9,
                "тревога без событий от часа не зависит");
        assertEquals(afternoon.caprice(), night.caprice(), 1e-9,
                "каприз без усталости от часа не зависит");
    }

    /**
     * Тело красит расположение духа. Голодная раздражается на просьбы сильнее
     * — это не событие, а состояние, и оно не должно теряться в промпте.
     */
    @Test
    void hungerMakesHerMoreIrritable(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        java.nio.file.Path file = dir.resolve("body.txt");
        // «последний раз ела шесть часов назад» — так тело и восстанавливается
        java.nio.file.Files.writeString(file, "ateAt="
                + (System.currentTimeMillis() - 6 * 3600_000L) + "\n");
        Body hungry = new Body(file);
        Body fed = new Body(null);
        fed.ate();

        Disposition hungryMood = at(RandomGenerator.getDefault(), clockAt(19));
        hungryMood.body(hungry);
        Disposition fedMood = at(RandomGenerator.getDefault(), clockAt(19));
        fedMood.body(fed);

        assertTrue(hungryMood.caprice() > fedMood.caprice() + 0.15,
                "голодная капризнее: " + hungryMood.caprice() + " vs " + fedMood.caprice());
    }

    /** Болезнь добавляет тревоги: больная прислушивается к себе и к чужим словам. */
    @Test
    void beingSickAddsAnxiety() {
        Body sick = new Body(null);
        sick.sick("горло", 24);

        Disposition healthyMood = at(RandomGenerator.getDefault(), clockAt(14));
        Disposition sickMood = at(RandomGenerator.getDefault(), clockAt(14));
        sickMood.body(sick);

        assertTrue(sickMood.anxiety() > healthyMood.anxiety() + 0.05,
                "больная тревожнее: " + sickMood.anxiety() + " vs " + healthyMood.anxiety());
    }

    /** Без тела поведение прежнее: состояние необязательно подключать. */
    @Test
    void noBodyMeansPlainBaseline() {
        Disposition plain = at(RandomGenerator.getDefault(), clockAt(14));
        assertEquals(0.0, plain.shame(), 1e-9);
        assertTrue(plain.caprice() > 0, "дневной каприз — небольшой, но есть");
    }
}
