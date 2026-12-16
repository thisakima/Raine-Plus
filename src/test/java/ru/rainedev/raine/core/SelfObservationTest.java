package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** Самосознание: что она замечает про свой день. */
class SelfObservationTest {

    private static RecentActivity dayWith(String... entries) {
        // RecentActivity без файла живёт в памяти — идеально для теста
        RecentActivity activity = new RecentActivity(null);
        for (String entry : entries) {
            activity.remember(entry);
        }
        return activity;
    }

    @Test
    void longEntriesStillCountAndBrowserTypingIsNotASentMessage() {
        var activity = new RecentActivity(null);
        for (int i = 0; i < 15; i++) activity.remember("camoufox_type: " + i);
        String prompt = new SelfObservation(activity, () -> "", () -> "").asPrompt();
        assertTrue(prompt.contains("browser"));
        assertFalse(prompt.contains("messages"));
        for (int i = 0; i < 15; i++) activity.remember("send_telegram_message: " + "а".repeat(500));
        prompt = new SelfObservation(activity, () -> "", () -> "").asPrompt();
        assertTrue(prompt.contains("15 messages"), prompt);
    }

    @Test
    void manyBrowserVisitsAreNoticed() {
        RecentActivity activity = dayWith(
                "camoufox_open: a", "camoufox_open: b", "camoufox_open: c",
                "camoufox_open: d", "camoufox_open: e", "camoufox_open: f");
        SelfObservation self = new SelfObservation(activity, () -> "", () -> "");

        String prompt = self.asPrompt();

        assertTrue(prompt.contains("browser"), prompt);
        assertTrue(prompt.contains("<about_your_day>"), prompt);
    }

    @Test
    void unansweredChatsAreNoticed() {
        SelfObservation self = new SelfObservation(dayWith("что-то"),
                () -> "you sent the last message in 3 chats", () -> "");

        assertTrue(self.asPrompt().contains("3 chats"));
    }

    @Test
    void quietDayHasNothingToReport() {
        SelfObservation self = new SelfObservation(dayWith("одно сообщение"), () -> "", () -> "");
        assertEquals("", self.asPrompt(), "замечать нечего — блока нет");
    }

    @Test
    void observationsAreCached() {
        // источник меняется между вызовами: без кэша второй вызов принёс бы
        // уже другой блок, а с кэшем — ровно тот же
        var unanswered = new java.util.concurrent.atomic.AtomicReference<>("");
        SelfObservation self = new SelfObservation(
                dayWith("camoufox_open: a", "camoufox_open: b", "camoufox_open: c",
                        "camoufox_open: d", "camoufox_open: e"),
                unanswered::get, () -> "");
        String first = self.asPrompt();
        unanswered.set("you sent the last message in 3 chats");

        String second = self.asPrompt();

        assertEquals(first, second, "в пределах окна блок не пересчитывается");
        assertFalse(first.contains("3 chats"), "свежая правка источника ждёт следующего окна");
        assertTrue(self.age().compareTo(java.time.Duration.ZERO) >= 0);
    }
}
