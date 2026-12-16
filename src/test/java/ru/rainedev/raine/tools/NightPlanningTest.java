package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class NightPlanningTest {
    @Test void recentlyPassedBedtimeCanBelongToYesterday() {
        var now = LocalDateTime.of(2026, 1, 1, 0, 15);
        assertEquals(now.minusMinutes(25), TelegramTools.parseClock("23:50", now));
        assertEquals(now.plusMinutes(15), TelegramTools.parseClock("00:30", now));
        assertEquals(now.plusHours(21), TelegramTools.parseClock("21:15", now));
        assertEquals(now.minusHours(2), TelegramTools.parseClock("22:15", now));
        assertEquals(now, TelegramTools.parseClock("00:15", now.minusHours(1)));
        assertNull(TelegramTools.parseClock("25:10", now));
    }
}
