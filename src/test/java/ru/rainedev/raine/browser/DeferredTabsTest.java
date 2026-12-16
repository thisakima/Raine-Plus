package ru.rainedev.raine.browser;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * «Вернусь к вкладке позже» — её собственное намерение, переживает паузу.
 * <p>
 * Часы подменяются: иначе «созрело» проверить можно только реальным
 * ожиданием минут, и тесты начинают утверждать «пока пусто» вместо самого
 * созревания — зелёные, но ничего не проверяющие.
 */
class DeferredTabsTest {

    /** Часы, которые можно двигать вперёд. */
    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-12-08T12:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @TempDir
    Path dir;

    @Test
    void deferralClampsToBounds() {
        DeferredTabs tabs = new DeferredTabs(dir.resolve("tabs.txt"));
        assertEquals(5, tabs.defer("https://vk.com/feed", "", 1), "минимум 5 минут");
        assertEquals(120, tabs.defer("https://vk.com/feed", "", 500), "максимум 2 часа");
        assertEquals(15, tabs.defer("https://vk.com/feed", "", 15));
    }

    @Test
    void dueReturnsOnlyRipeAndForgetsThem() {
        MovableClock clock = new MovableClock();
        DeferredTabs tabs = new DeferredTabs(dir.resolve("tabs.txt"), clock);
        tabs.defer("https://example.com/a", "статья", 5);
        tabs.defer("https://example.com/b", "видео", 120);

        assertTrue(tabs.due().isEmpty(), "ни одна ещё не созрела");
        assertEquals(2, tabs.size(), "и обе остались ждать");

        // прошло 6 минут: пятиминутная созрела, двухчасовая ещё нет
        clock.advance(Duration.ofMinutes(6));
        List<DeferredTabs.Tab> ripe = tabs.due();
        assertEquals(1, ripe.size(), "созрела ровно одна: " + ripe);
        assertEquals("статья", ripe.getFirst().title(), "и это именно пятиминутная");
        assertEquals(1, tabs.size(), "созревшая убрана, вторая ждёт");

        // прошло ещё два часа: созрела и вторая
        clock.advance(Duration.ofHours(2));
        assertEquals(1, tabs.due().size());
        assertEquals(0, tabs.size(), "больше напоминать не о чем");
    }

    @Test
    void survivesRestart(@TempDir Path dir2) throws Exception {
        Path file = dir2.resolve("tabs.txt");
        DeferredTabs first = new DeferredTabs(file);
        first.defer("https://tiktok.com/@someone", "танцы", 15);
        first.defer("https://vk.com/im", "переписка", 30);

        DeferredTabs second = new DeferredTabs(file);
        assertEquals(2, second.size(), "намерения переживают перезапуск");
        assertEquals(30, second.defer("https://vk.com/im", "переписка", 30),
                "повтор той же вкладки заменяет старую запись, а не плодит");
        assertEquals(2, second.size());
    }

    @Test
    void dueForgetWhatReminded() {
        MovableClock clock = new MovableClock();
        DeferredTabs tabs = new DeferredTabs(null, clock);
        tabs.defer("https://example.com", "что-то", 10);
        assertTrue(tabs.due().isEmpty());
        assertEquals(1, tabs.size());

        // созрела — напомнили один раз и забыли: повторного напоминания нет
        clock.advance(Duration.ofMinutes(11));
        assertEquals(1, tabs.due().size(), "созревшая вкладка напоминается");
        assertTrue(tabs.due().isEmpty(), "и второй раз уже не напоминается");
        assertEquals(0, tabs.size());
    }

    @Test
    void millisUntilNextIsBounded() {
        DeferredTabs tabs = new DeferredTabs(null);
        assertEquals(Long.MAX_VALUE, tabs.millisUntilNext(), "пусто — ждать нечего");
        tabs.defer("https://example.com", "", 5);
        long until = tabs.millisUntilNext();
        assertTrue(until > 0 && until <= 5 * 60 * 1000, "до ближайшего: " + until);
    }
}
