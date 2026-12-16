package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplyRemindersTest {
    @TempDir Path dir;
    private final Clock clock = Clock.fixed(Instant.ofEpochMilli(100_000), ZoneOffset.UTC);

    @Test void observationKeepsTheDirectionOfTheConversation() {
        var pending = new PendingReplies(dir.resolve("pending"), clock);
        assertEquals("", pending.asObservation());
        pending.markSent(1, "friend", "привет");
        assertEquals("you sent the last message in 1 chat", pending.asObservation());
        pending.markAnswered(1);
        assertEquals("", pending.asObservation());
    }

    @Test void informalPromiseAlsoWorksWithShortSpelling() {
        var replies = new DeferredReplies(dir.resolve("deferred"), clock);
        replies.checkLastSent(1, "friend", "ща не скину");
        assertTrue(replies.due(0).isEmpty());
        replies.checkLastSent(1, "friend", "ща скину");
        assertEquals(1, replies.due(0).size());
    }

    @Test void genericTimeWordsDoNotCreatePromises() {
        DeferredReplies replies = new DeferredReplies(dir.resolve("deferred"), clock);
        for (String text : new String[] {"щас ем", "потом пошла домой", "я на паре", "занята", "скоро каникулы",
                "позже не напишу", "сейчас не отвечу", "скину через телеграм", "скину через 2гис", "скину через пару друзей"}) {
            replies.checkLastSent(1, "friend", text);
            assertTrue(replies.due(0).isEmpty(), text);
        }
    }

    @Test void explicitPromiseIsOneShotAndContinuationClosesIt() {
        Path file = dir.resolve("deferred");
        DeferredReplies replies = new DeferredReplies(file, clock);
        replies.checkLastSent(1, "friend", "на паре, потом напишу");
        assertTrue(replies.due(1).isEmpty());
        assertEquals(1, replies.due(0).size());
        assertTrue(replies.due(0).isEmpty());
        replies = new DeferredReplies(file, clock);
        assertTrue(replies.due(0).isEmpty(), "Reminder must stay consumed across restart");
        replies.checkLastSent(1, "friend", "вот что я хотела рассказать");
        replies.checkLastSent(1, "friend", "скину позже");
        assertEquals(1, replies.due(0).size(), "A new promise is possible after the old one is fulfilled");
    }

    @Test void confirmedContinuationBeforeDeadlineClosesThePromise() {
        DeferredReplies replies = new DeferredReplies(dir.resolve("deferred"), clock);
        replies.checkLastSent(1, "friend", "отвечу позже");
        replies.checkLastSent(1, "friend", "встречаемся у входа в семь");
        assertTrue(replies.due(0).isEmpty());
    }

    @Test void repeatedPromiseAndTypoCorrectionDoNotRearmReminder() {
        DeferredReplies replies = new DeferredReplies(dir.resolve("deferred"), clock);
        replies.checkLastSent(1, "friend", "позже расскажу");
        assertEquals(1, replies.due(0).size());
        replies.checkLastSent(1, "friend", "*расскажу");
        replies.checkLastSent(1, "friend", "расскажу потом");
        assertTrue(replies.due(0).isEmpty());
    }

    @Test void aFollowUpCannotCreateAnEndlessNudgeChain() {
        Path file = dir.resolve("pending");
        PendingReplies replies = new PendingReplies(file, clock);
        replies.markSent(1, "friend", "как дела?");
        assertTrue(replies.stale(1).isEmpty());
        assertEquals(1, replies.stale(0).size());
        assertTrue(replies.stale(0).isEmpty());
        replies.markSent(1, "friend", "ты где?");
        assertTrue(replies.stale(0).isEmpty());
        replies = new PendingReplies(file, clock);
        replies.markSent(1, "friend", "ау");
        assertTrue(replies.stale(0).isEmpty());
        replies.markAnswered(1);
        replies.markSent(1, "friend", "а завтра?");
        assertEquals(1, replies.stale(0).size());
    }

    @Test void markAnsweredReportsWhetherSheWasActuallyWaiting() {
        PendingReplies replies = new PendingReplies(dir.resolve("pending"), clock);
        // никому не писала — входящее ничего не «отпускает»
        assertFalse(replies.markAnswered(1), "не ждала — нечего закрывать");
        assertFalse(replies.markAnswered(2), "и в другом чате тоже");

        replies.markSent(1, "friend", "как дела?");
        assertTrue(replies.markAnswered(1), "ждала — долг закрыт");
        assertFalse(replies.markAnswered(1), "повторно закрывать нечего");
    }

    @Test void unreadLegacyEntriesCannotTriggerUnverifiedFollowUps() throws Exception {
        Path deferred = dir.resolve("deferred");
        Path pending = dir.resolve("pending");
        String legacy = "1|friend|1|потом напишу\n";
        Files.writeString(deferred, legacy);
        Files.writeString(pending, legacy);
        assertTrue(new DeferredReplies(deferred, clock).due(0).isEmpty());
        assertTrue(new PendingReplies(pending, clock).stale(0).isEmpty());
        assertEquals(legacy, Files.readString(deferred), "Loading must not erase the legacy file");
        assertEquals(legacy, Files.readString(pending));
    }

    @Test void onlyTheThreeDisplayedRemindersAreConsumed() {
        DeferredReplies deferred = new DeferredReplies(dir.resolve("deferred"), clock);
        PendingReplies pending = new PendingReplies(dir.resolve("pending"), clock);
        for (int i = 0; i < 5; i++) {
            deferred.checkLastSent(i, "friend", "напишу позже");
            pending.markSent(i, "friend", "привет");
        }
        assertEquals(3, deferred.due(0).size());
        assertEquals(2, deferred.due(0).size());
        assertTrue(deferred.due(0).isEmpty());
        assertEquals(3, pending.stale(0).size());
        assertEquals(2, pending.stale(0).size());
        assertTrue(pending.stale(0).isEmpty());
    }

    @Test void lookItUpPromisesAreTrackedToo() {
        DeferredReplies replies = new DeferredReplies(dir.resolve("deferred"), clock);
        // «щас гляну» — обещание, а не болтовня: она должна вернуться с ответом
        for (String text : new String[] {"щас гляну", "потом посмотрю", "сейчас проверю",
                "скоро скину, погуглю"}) {
            replies.checkLastSent(1, "friend", text);
            assertEquals(1, replies.due(0).size(), text);
            replies.done(1);
        }
        // «не посмотрю» — отрицание, обещания нет
        replies.checkLastSent(1, "friend", "не посмотрю это сегодня");
        assertTrue(replies.due(0).isEmpty());
    }

    @Test void calendarPromisesRespectTheLocalDayOfTheOriginalMessage() {
        var zone = ZoneOffset.ofHours(3);
        var noon = Clock.fixed(Instant.parse("2026-12-15T09:00:00Z"), zone);
        var file = dir.resolve("calendar");
        var replies = new DeferredReplies(file, noon);
        replies.checkLastSent(1, "friend", "скину вечером");
        replies.checkLastSent(2, "friend", "завтра вечером напишу");
        replies.checkLastSent(3, "friend", "завтра посмотрю");
        assertEquals(java.time.Duration.ofHours(5).toMillis(), replies.millisUntilNext(0));
        assertTrue(replies.due(0).isEmpty());
        replies = new DeferredReplies(file, Clock.offset(noon, java.time.Duration.ofHours(5)));
        assertEquals(1, replies.due(0).getFirst().chatId());
        replies = new DeferredReplies(file, Clock.offset(noon, java.time.Duration.ofHours(24)));
        assertEquals(java.util.List.of(3L), replies.due(0).stream().map(DeferredReplies.Entry::chatId).toList());
        assertEquals(java.time.Duration.ofHours(5).toMillis(), replies.millisUntilNext(0));
        replies = new DeferredReplies(file, Clock.offset(noon, java.time.Duration.ofHours(29)));
        assertEquals(2, replies.due(0).getFirst().chatId());
    }

    @Test void promisedIntervalsOverrideTheGenericDelayAndSurviveRestart() {
        var file = dir.resolve("deferred");
        long generic = 20 * 60_000L;
        for (var item : java.util.Map.of("через час скину, погуглю", 60, "через 2 часа напишу", 120,
                "скину через 5 мин", 5, "гляну через минуту", 1, "через полчаса отвечу", 30,
                "ЧЕРЕЗ 3Ч НАПИШУ", 180).entrySet()) {
            var replies = new DeferredReplies(file, clock);
            replies.checkLastSent(1, "friend", item.getKey());
            long expected = item.getValue() * 60_000L;
            assertEquals(expected, replies.millisUntilNext(generic), item.getKey());
            assertTrue(replies.due(generic).isEmpty());
            replies = new DeferredReplies(file, Clock.offset(clock, java.time.Duration.ofMillis(expected)));
            assertEquals(1, replies.due(generic).size());
            assertTrue(replies.due(generic).isEmpty());
            replies.done(1);
        }
    }

    @Test void writtenIntervalsUseTheSameDeadlineAfterRestart() {
        var file = dir.resolve("intervals");
        long generic = 20 * 60_000L;
        for (var item : java.util.Map.of("напишу через два часа", 120, "гляну через пару минут", 2,
                "через день скину", 1440, "отвечу через три дня", 4320, "через 2 днЯ напишу", 2880,
                "проверю через полтора часа", 90, "через 1 час 15 минут вернусь", 75).entrySet()) {
            var replies = new DeferredReplies(file, clock);
            replies.checkLastSent(1, "friend", item.getKey());
            long expected = item.getValue() * 60_000L;
            assertEquals(expected, replies.millisUntilNext(generic), item.getKey());
            replies = new DeferredReplies(file, Clock.offset(clock, java.time.Duration.ofMillis(expected - 1)));
            assertTrue(replies.due(generic).isEmpty());
            assertEquals(1, replies.millisUntilNext(generic));
            replies.done(1);
        }
    }

    @Test void compactAndFractionalPromisesUseTheirActualDuration() {
        var file = dir.resolve("compact");
        for (var item : java.util.Map.of("скину через пять минут", 5, "отвечу через 1,5 часа", 90,
                "напишу через 1ч30м", 90, "гляну через неделю", 10080, "вернусь через 0.25ч", 15,
                "проверю через 2 недели", 20160, "через час и 5 минут напишу", 65).entrySet()) {
            var replies = new DeferredReplies(file, clock);
            replies.checkLastSent(1, "friend", item.getKey());
            assertEquals(item.getValue() * 60_000L, new DeferredReplies(file, clock)
                    .millisUntilNext(20 * 60_000L), item.getKey());
            replies.done(1);
        }
    }

    @Test void explicitComebackIsDueOnlyAtItsTime() {
        DeferredReplies replies = new DeferredReplies(dir.resolve("deferred"), clock);
        // прочитала и не ответила: вернётся через час, не раньше
        replies.defer(1, "friend", "на паре, потом отвечу", 60 * 60_000L);
        assertTrue(replies.due(0).isEmpty(), "до срока возврата не напоминаем");
        // из-за фиксированных часов в тесте сдвигаем время через новый файл:
        // проще проверить, что после срока запись созревает
        replies = new DeferredReplies(dir.resolve("deferred"),
                Clock.offset(clock, java.time.Duration.ofHours(2)));
        var due = replies.due(0);
        assertEquals(1, due.size(), "после срока пора возвращаться");
        assertEquals("на паре, потом отвечу", due.getFirst().trigger());
        assertTrue(replies.due(0).isEmpty(), "напоминание одноразовое");
    }

    @Test void explicitComebackSurvivesRestartAndIsCancelledByReply() {
        Path file = dir.resolve("deferred");
        DeferredReplies replies = new DeferredReplies(file, clock);
        replies.defer(1, "friend", "прочитала, отвечу позже", 30 * 60_000L);

        DeferredReplies reloaded = new DeferredReplies(file,
                Clock.offset(clock, java.time.Duration.ofMinutes(31)));
        assertEquals(1, reloaded.due(0).size(), "возврат переживает перезапуск");

        // собеседник написал — отложенное больше не нужно
        reloaded.cancelIfAnswered(1);
        assertTrue(reloaded.due(0).isEmpty());
    }

    @Test void pendingReplyOnlyShortensTheWaitUntilItIsShownOrAnswered() {
        var file = dir.resolve("wait");
        var pending = new PendingReplies(file, clock);
        assertEquals(Long.MAX_VALUE, pending.millisUntilNext(1000));
        pending.markSent(1, "friend", "привет");
        assertEquals(1000, pending.millisUntilNext(1000));
        pending = new PendingReplies(file, Clock.offset(clock, java.time.Duration.ofSeconds(1)));
        assertEquals(0, pending.millisUntilNext(1000));
        assertEquals(1, pending.stale(1000).size());
        assertEquals(Long.MAX_VALUE, pending.millisUntilNext(1000));
        pending.markSent(2, "another", "привет");
        pending.markAnswered(2);
        assertEquals(Long.MAX_VALUE, pending.millisUntilNext(1000));
    }

    @Test void olderMessagesAfterRestartDoNotCancelNewerPromisesOrWaits() {
        var pending = new PendingReplies(dir.resolve("pending"), clock);
        var deferred = new DeferredReplies(dir.resolve("deferred"), clock);
        pending.markSent(42, "friend", "потом напишу");
        deferred.checkLastSent(42, "friend", "потом напишу");
        pending = new PendingReplies(dir.resolve("pending"), clock);
        deferred = new DeferredReplies(dir.resolve("deferred"), clock);
        assertFalse(pending.markAnswered(42, 99));
        deferred.cancelIfAnswered(42, 99);
        assertEquals(1, pending.waitingCount());
        assertEquals(10, deferred.millisUntilNext(10));
        assertTrue(pending.markAnswered(42, 101));
        deferred.cancelIfAnswered(42, 101);
        assertEquals(Long.MAX_VALUE, deferred.millisUntilNext(10));
    }

    @Test void newPromiseInTheSameChatDoesNotValidateAnOldReminder() {
        var deferred = new DeferredReplies(dir.resolve("deferred"), clock);
        deferred.defer(42, "friend", "first", 0);
        var first = deferred.due(0).getFirst();
        var reminder = new ReplyReminder(ReplyReminder.Kind.DEFERRED, 42, first.atMillis());
        assertTrue(reminder.current(deferred, null));
        deferred = new DeferredReplies(dir.resolve("deferred"), Clock.offset(clock, java.time.Duration.ofHours(1)));
        deferred.defer(42, "friend", "second", 0);
        assertEquals(1, deferred.due(0).size());
        assertFalse(reminder.current(deferred, null));
    }
}
