package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** Сон, усталость и недосып в Mood: тело влияет на день, как у человека. */
class MoodHumanBodyTest {

    /**
     * Полдень фиксированного дня: энергия в тестах не должна зависеть от
     * того, когда их запустили. Ночью база Mood у самого дна (0.10), и
     * «стало хуже на 0.2» доказать нельзя — шкала упирается в ноль.
     */
    private static Mood noonMood() {
        return new Mood(java.util.random.RandomGenerator.getDefault(), fixedNoon());
    }

    private static Clock fixedNoon() {
        return Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneId.of("UTC"));
    }

    @Test
    void sleepDeprivationDarkensTheDay() {
        Mood mood = noonMood();
        double before = mood.energy();

        // планировала 8 часов (480 мин), проспала 2 — весь день вялая
        mood.sleptFor(120, 480);

        assertTrue(mood.energy() < before, "недосып бьёт по энергии: "
                + before + " → " + mood.energy());
    }

    @Test
    void goodLongSleepSlightlyRefreshes() {
        Mood mood = noonMood();
        double before = mood.energy();
        mood.sleptFor(510, 480); // 8.5 часов при плане в 8

        // бонус мал, но он есть: выспанность — норма, а не событие.
        // (energy() всегда >= 0.05 из-за clamp — «не отрицательно» не проверяет ничего)
        double gained = mood.energy() - before;
        assertTrue(gained > 0, "хороший сон немного бодрит: " + before + " → " + mood.energy());
        assertTrue(gained <= 0.1, "и это именно немного: +" + gained);
    }

    @Test
    void noPlanMeansNoPenalty() {
        Mood mood = noonMood();
        double before = mood.energy();
        mood.sleptFor(60, 0); // плана не было — не с чем сравнивать

        // ни штрафа, ни бонуса: короткий сон без плана состояние не меняет
        assertEquals(before, mood.energy(), 1e-9,
                "без плана энергия остаётся прежней: " + before + " → " + mood.energy());
    }

    @Test
    void allNighterIsPunishedHard() {
        Mood mood = noonMood();
        double before = mood.energy();
        mood.sleptFor(0, 480); // легла по плану, но не спала вовсе

        assertTrue(mood.energy() < before - 0.2,
                "бессонная ночь должна быть заметной: " + before + " → " + mood.energy());
    }

    @Test
    void activityCostsEnergy() {
        Mood mood = noonMood();
        double before = mood.energy();

        mood.activitySpent("час в ленте");
        mood.activitySpent("возня с сайтом");

        assertTrue(mood.energy() < before, "деятельность утомляет: "
                + before + " → " + mood.energy());
    }

    /**
     * Долг сна копится: две плохие ночи подряд хуже одной. Раньше недосып
     * растворялся в получасовом дрейфе, и к обеду от бессонной ночи не
     * оставалось ничего.
     */
    @Test
    void sleepDebtAccumulatesAcrossNights() {
        Mood oneBadNight = noonMood();
        oneBadNight.sleptFor(180, 480);

        Mood twoBadNights = noonMood();
        twoBadNights.sleptFor(180, 480);
        twoBadNights.sleptFor(180, 480);

        assertTrue(twoBadNights.energy() < oneBadNight.energy(),
                "вторая плохая ночь добивает: " + twoBadNights.energy() + " vs " + oneBadNight.energy());
        assertTrue(twoBadNights.asPromptSuffix().contains("sleep"),
                "долг сна должен быть виден в состоянии: " + twoBadNights.asPromptSuffix());
    }

    /** Выспалась — долг гасится, но не мгновенно: одна ночь не отменяет неделю. */
    @Test
    void goodSleepPaysBackSomeDebt() {
        Mood mood = noonMood();
        mood.sleptFor(0, 480);      // всю ночь не спала
        double afterAllNighter = mood.energy();

        mood.sleptFor(510, 480);    // следующая ночь — с запасом
        assertTrue(mood.energy() > afterAllNighter,
                "хорошая ночь возвращает силы: " + afterAllNighter + " → " + mood.energy());
    }

    @Test
    void clockHourDoesNotDecideEnergy() {
        // таблицы по часу больше нет: фон одинаков в любое время суток,
        // энергию двигают сон и бодрствование, а не календарь
        assertEquals(Mood.baseEnergy(3), Mood.baseEnergy(12));
        assertEquals(Mood.baseEnergy(0), Mood.baseEnergy(23));
    }

    /** Ночью порывы не запрещены расписанием: решает бодрствование, а не час. */
    @Test
    void nightImpulsesAreNotBannedByClock() {
        for (int hour = 1; hour < 7; hour++) {
            assertFalse(InnerLife.inQuietHours(LocalTime.of(hour, 0)),
                    "час " + hour + ": тихих часов по расписанию нет");
        }
    }
}
