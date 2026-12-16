package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Свои затеи на длинную дистанцию: то, что связывает дни в одну жизнь.
 * <p>
 * Главное свойство — они живут неделями, не превращаются в список задач и
 * переживают перезапуск. Бросить — нормально; закрытое и брошенное не
 * ворошат напоминаниями.
 */
class IntentionsTest {

    private static final class MovableClock extends Clock {
        private Instant now;

        MovableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static MovableClock clock() {
        return new MovableClock(Instant.parse("2026-12-06T12:00:00Z"));
    }

    @Test
    void startedProjectShowsUpInContext() {
        Intentions intentions = new Intentions(null, clock());
        intentions.add("учусь играть на гитаре", "выучила аккорд Am");

        String prompt = intentions.asPrompt();
        assertTrue(prompt.contains("<things_you're_up_to>"), prompt);
        assertTrue(prompt.contains("гитаре"), prompt);
        assertTrue(prompt.contains("выучила аккорд Am"), prompt);
        // это факт о ней, а не задание: никаких приказов в блоке
        assertFalse(prompt.toLowerCase(java.util.Locale.ROOT).contains("you must"), prompt);
    }

    @Test
    void emptyListStaysSilent() {
        Intentions intentions = new Intentions(null, clock());
        assertEquals("", intentions.asPrompt(), "нет затей — промпт не засоряется");
        assertTrue(intentions.describe().contains("haven't started"), intentions.describe());
    }

    @Test
    void blankProjectIsRejected() {
        Intentions intentions = new Intentions(null, clock());
        assertThrows(IllegalArgumentException.class, () -> intentions.add("   ", ""));
        assertEquals(0, intentions.activeCount());
    }

    @Test
    void doneAndDroppedLeaveTheActiveList() {
        Intentions intentions = new Intentions(null, clock());
        var first = intentions.add("собрать плейлист на зиму", "");
        var second = intentions.add("дочитать книгу", "");

        assertTrue(intentions.done(first.id()));
        assertTrue(intentions.drop(second.id()));
        assertEquals(0, intentions.activeCount());
        assertEquals("", intentions.asPrompt(), "закрытое не висит в контексте");
        // но в полном списке видно, чем это кончилось
        assertTrue(intentions.describe().contains("done"), intentions.describe());
        assertTrue(intentions.describe().contains("dropped"), intentions.describe());
    }

    @Test
    void progressMovesTheQuietClock() {
        MovableClock clock = clock();
        Intentions intentions = new Intentions(null, clock);
        var project = intentions.add("написать штуку для себя", "");

        clock.advance(Duration.ofDays(6));
        assertTrue(intentions.update(project.id(), "сделала первый экран"));
        assertTrue(intentions.asPrompt().contains("сделала первый экран"), intentions.asPrompt());
        // после движения «тихо N дней» сбрасывается: работа идёт
        assertFalse(intentions.asPrompt().contains("untouched for"), intentions.asPrompt());
    }

    @Test
    void staleProjectIsNudgedButOnlyOnceAWeek() {
        MovableClock clock = clock();
        Intentions intentions = new Intentions(null, clock);
        intentions.add("разобраться с сетями", "");

        // на третий день — рано
        clock.advance(Duration.ofDays(3));
        assertTrue(intentions.dueForNudge(1).isEmpty(), "три дня — ещё не забыто");

        clock.advance(Duration.ofDays(2));
        assertEquals(1, intentions.dueForNudge(1).size(), "пять дней тишины — можно вспомнить");

        // сразу второй раз не напоминаем
        assertTrue(intentions.dueForNudge(1).isEmpty(), "не долбим одним и тем же");

        clock.advance(Duration.ofDays(8));
        assertEquals(1, intentions.dueForNudge(1).size(), "через неделю — снова уместно");
    }

    @Test
    void nudgesSkipClosedProjects() {
        MovableClock clock = clock();
        Intentions intentions = new Intentions(null, clock);
        var project = intentions.add("сделать что-то", "");
        intentions.done(project.id());

        clock.advance(Duration.ofDays(30));
        assertTrue(intentions.dueForNudge(5).isEmpty(), "закрытое не ворошат");
    }

    @Test
    void malformedAndDuplicateIdsCannotShadowAnExistingProject(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("intentions.txt");
        java.nio.file.Files.writeString(file, """
                0\tzero\t\tACTIVE\t1\t1\t0
                7\tkeep\t\tACTIVE\t1\t1\t0
                7\tduplicate\t\tACTIVE\t2\t2\t0
                8\t   \t\tACTIVE\t1\t1\t0
                """);
        var loaded = new Intentions(file, clock());
        assertEquals(1, loaded.activeCount());
        assertEquals("keep", loaded.active().getFirst().text());
        assertEquals(8, loaded.add("new", "").id());
    }

    @Test
    void lastProjectIdCannotBeReusedAfterRestart(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("intentions.txt");
        java.nio.file.Files.writeString(file, (Long.MAX_VALUE - 1) + "\told\t\tACTIVE\t1\t1\t0\n");
        assertEquals(Long.MAX_VALUE, new Intentions(file, clock()).add("last", "").id());
        java.nio.file.Files.writeString(file, "1\tearlier\t\tACTIVE\t1\t1\t0\n",
                java.nio.file.StandardOpenOption.APPEND);
        var loaded = new Intentions(file, clock());
        assertThrows(IllegalStateException.class, () -> loaded.add("duplicate", ""));
        assertEquals(3, loaded.activeCount());
    }

    @Test
    void projectsSurviveRestart(@TempDir Path dir) {
        Path file = dir.resolve("intentions.txt");
        MovableClock clock = clock();
        Intentions first = new Intentions(file, clock);
        var project = first.add("учить гитару", "знаю три аккорда");

        Intentions second = new Intentions(file, clock);
        assertEquals(1, second.activeCount());
        assertTrue(second.asPrompt().contains("три аккорда"), second.asPrompt());
        // id не переиспользуется после перезапуска
        assertTrue(second.add("новое дело", "").id() > project.id());
    }

    @Test
    void tabsAndNewlinesDoNotBreakTheFile(@TempDir Path dir) {
        Path file = dir.resolve("intentions.txt");
        Intentions first = new Intentions(file, clock());
        first.add("дело\tс табом", "заметка\nс переводом строки");

        Intentions second = new Intentions(file, clock());
        assertEquals(1, second.activeCount(), "битая строка не должна съесть запись");
        assertTrue(second.asPrompt().contains("дело с табом"), second.asPrompt());
    }

    @Test
    void promptIsCappedSoItStaysAHeadlineNotATaskList() {
        Intentions intentions = new Intentions(null, clock());
        for (int i = 0; i < 12; i++) {
            intentions.add("дело номер " + i, "");
        }
        String prompt = intentions.asPrompt();
        long shown = prompt.lines().filter(line -> line.startsWith("- [")).count();
        assertTrue(shown <= 6, "в контексте не больше шести затей: " + shown);
        assertEquals(12, intentions.activeCount(), "но хранятся все");
    }
}
