package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalTime;
import org.junit.jupiter.api.Test;

class SurroundingsTest {

    @Test
    void namesThePartOfDayTheWayPeopleDo() {
        assertEquals("late night", Surroundings.partOfDay(LocalTime.of(3, 0)));
        assertEquals("morning", Surroundings.partOfDay(LocalTime.of(8, 0)));
        assertEquals("afternoon", Surroundings.partOfDay(LocalTime.of(14, 0)));
        assertEquals("evening", Surroundings.partOfDay(LocalTime.of(20, 0)));
        assertEquals("night", Surroundings.partOfDay(LocalTime.of(23, 30)));
    }

    @Test
    void weatherCodesBecomeWordsNotNumbers() {
        assertEquals("clear", Surroundings.describe(0));
        assertEquals("rain", Surroundings.describe(61));
        assertEquals("snow", Surroundings.describe(73));
        assertEquals("a thunderstorm", Surroundings.describe(95));
    }

    @Test
    void unknownWeatherCodeDoesNotBreakAnything() {
        assertEquals("unclear weather", Surroundings.describe(12345));
    }

    @Test
    @SuppressWarnings("deprecation") // Проверяем совместимость старого конструктора.
    void surroundingsAreAlwaysOn() {
        // around_enabled убран из конфига: состояние не выключается,
        // даже старый конструктор с enabled=false его только игнорирует
        String suffix = new Surroundings(false, 55.75, 37.62).asPromptSuffixWithoutWeather();
        assertTrue(suffix.contains("<around_you>"), suffix);
        assertTrue(new Surroundings(false, 55.75, 37.62).enabled(), "enabled всегда true");
    }

    @Test
    void promptMentionsTimeOfDay() {
        // погоду в тесте не спрашиваем — важно, что время суток есть всегда.
        // asPromptSuffix ходил бы в настоящий погодный API и вешал прогон
        // без интернета на таймаут
        String suffix = new Surroundings(0, 0).asPromptSuffixWithoutWeather();

        assertTrue(suffix.contains("<around_you>"), suffix);
        assertTrue(suffix.contains("Now") || suffix.contains("evening") || suffix.contains("night") || suffix.contains("morning"), suffix);
    }
}
