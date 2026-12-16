package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Привычки: ритм, выученный из прожитых дней, а не из таблицы в коде. */
class HabitsTest {

    @TempDir
    Path dir;

    /** Архив дня с записями «HH:mm tool: …». */
    private Path archive(String name, String... lines) throws Exception {
        Path file = dir.resolve("recent_activity-" + name + ".txt");
        Files.writeString(file, "day " + name + "\n" + String.join("\n", lines) + "\n");
        return file;
    }

    private Habits habits() {
        return new Habits(dir.resolve("recent_activity.txt"));
    }

    @Test
    void repeatedEveningBrowsingBecomesAHabit() throws Exception {
        // неделю подряд в девять вечера — лента
        for (int day = 1; day <= 5; day++) {
            archive("2026-12-0" + day,
                    "21:05 camoufox_open: https://www.tiktok.com/feed",
                    "21:40 camoufox_scroll: лента",
                    "09:10 send_telegram_message: утро");
        }

        String prompt = habits().asPrompt(LocalTime.of(21, 0));

        assertTrue(prompt.contains("browsing"), prompt);
        assertFalse(prompt.contains("chatting"), "утренние чаты — не вечерняя привычка: " + prompt);
    }

    @Test
    void morningChattingIsItsOwnHabit() throws Exception {
        for (int day = 1; day <= 4; day++) {
            archive("2026-12-" + (10 + day),
                    "09:15 send_telegram_message: привет",
                    "21:05 camoufox_open: https://vk.com/feed");
        }

        String prompt = habits().asPrompt(LocalTime.of(9, 0));

        assertTrue(prompt.contains("chatting"), prompt);
    }

    @Test
    void oneOffDayIsNotAHabit() throws Exception {
        archive("2026-12-01", "21:05 camoufox_open: https://tiktok.com/feed");

        assertEquals("", habits().asPrompt(LocalTime.of(21, 0)),
                "один день — случайность, не привычка");
    }

    @Test
    void nothingAtThisHourMeansNoBlock() throws Exception {
        for (int day = 1; day <= 5; day++) {
            archive("2026-12-0" + day, "21:05 camoufox_open: https://tiktok.com/feed");
        }

        assertEquals("", habits().asPrompt(LocalTime.of(7, 0)),
                "в семь утра вечерней привычки нет");
    }

    @Test
    void oldEntriesWithoutTimeAreSkipped() throws Exception {
        // записи до появления времени не должны ломать разбор
        archive("2026-12-01", "send_telegram_message: старый формат без времени");
        archive("2026-12-02", "camoufox_open: https://tiktok.com/feed");
        archive("2026-12-03", "21:00 camoufox_open: https://tiktok.com/feed");

        assertDoesNotThrow(() -> habits().asPrompt(LocalTime.of(21, 0)));
    }

    @Test
    void hourToleranceCatchesNeighbourHours() throws Exception {
        for (int day = 1; day <= 4; day++) {
            archive("2026-12-0" + day, "20:30 camoufox_open: https://tiktok.com/feed");
        }

        // 21:00 и 20:30 — один и тот же вечер
        assertTrue(habits().asPrompt(LocalTime.of(21, 0)).contains("browsing"));
    }

    @Test
    void manyActionsInOneEveningCountAsOneDay() throws Exception {
        for (int day = 1; day <= 5; day++) {
            archive("2026-12-0" + day,
                    "20:10 camoufox_open: https://tiktok.com/a",
                    "20:20 camoufox_open: https://tiktok.com/b",
                    "20:30 camoufox_open: https://tiktok.com/c");
        }
        // три открытия за вечер — всё равно один вечер, привычка от этого
        // не становится «втрое сильнее»: нужны разные дни
        String prompt = habits().asPrompt(LocalTime.of(20, 0));
        assertTrue(prompt.contains("browsing"), prompt);
        assertFalse(prompt.contains("times"), "счёт дней, а не действий: " + prompt);
    }

    @Test
    void singleEveningAcrossHoursIsNotAHabit() throws Exception {
        // регресс: один день с действиями в 20, 21 и 22 часа давал 3 «дня»
        // и рождал ложную привычку
        archive("2026-12-01",
                "20:05 camoufox_open: https://tiktok.com/a",
                "21:05 camoufox_open: https://tiktok.com/b",
                "22:05 camoufox_open: https://tiktok.com/c");

        assertEquals("", habits().asPrompt(LocalTime.of(21, 0)),
                "один вечер в трёх часах — не привычка");
    }

    @Test
    void impossibleDatesTimesAndMalformedSeparatorsCannotFormAHabit() throws Exception {
        for (String date : java.util.List.of("2026-02-29", "2026-04-31", "2026-13-01")) {
            archive(date, "20:01 send_telegram_message: hello");
        }
        for (int day = 1; day <= 3; day++) {
            archive("2026-03-0" + day, "21:67 camoufox_open: a", "21:xx camoufox_open: b",
                    "21:27Xcamoufox_open: c");
        }
        assertEquals("", habits().asPrompt(LocalTime.of(21, 0)));
    }
}
