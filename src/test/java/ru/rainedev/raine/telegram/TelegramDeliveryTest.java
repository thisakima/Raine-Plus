package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.*;

import it.tdlight.jni.TdApi;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TelegramDeliveryTest {
    @TempDir Path dir;

    private static final class TestClock extends Clock {
        long millis = 100_000;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochMilli(millis); }
    }

    private TelegramDelivery tracker(Path file) {
        TelegramDelivery tracker = new TelegramDelivery(file, Clock.systemUTC(), Duration.ofMillis(15), Duration.ZERO);
        tracker.connection(true);
        return tracker;
    }

    private static TdApi.SendMessage text(long chat, String text) {
        TdApi.SendMessage send = new TdApi.SendMessage();
        send.chatId = chat;
        TdApi.InputMessageText content = new TdApi.InputMessageText();
        content.text = new TdApi.FormattedText(text, new TdApi.TextEntity[0]);
        send.inputMessageContent = content;
        return send;
    }

    private static TdApi.Message message(long chat, long id, boolean pending) {
        TdApi.Message message = new TdApi.Message();
        message.chatId = chat;
        message.id = id;
        message.isOutgoing = true;
        if (pending) message.sendingState = new TdApi.MessageSendingStatePending();
        return message;
    }

    private static TdApi.AddMessageReaction reaction() {
        TdApi.AddMessageReaction request = new TdApi.AddMessageReaction();
        request.chatId = 1;
        request.messageId = 42;
        request.reactionType = new TdApi.ReactionTypeEmoji("🔥");
        return request;
    }

    @Test void offlineAndSettlingNeverSubmit() {
        TestClock clock = new TestClock();
        TelegramDelivery tracker = new TelegramDelivery(null, clock, Duration.ofMillis(15), Duration.ofSeconds(3));
        AtomicInteger submissions = new AtomicInteger();
        var send = (java.util.function.Supplier<CompletableFuture<TdApi.Message>>) () -> {
            submissions.incrementAndGet();
            return CompletableFuture.completedFuture(message(1, 100, false));
        };
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(text(1, "hello"), send));
        tracker.connection(true);
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(text(1, "hello"), send));
        assertEquals(0, submissions.get());
        clock.millis += 3000;
        assertEquals(100, tracker.execute(text(1, "hello"), send).id);
        tracker.connection(false);
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(text(1, "new"), send));
        assertEquals(1, submissions.get());
    }

    @Test void pendingIsNotSuccessAndLateConfirmationDoesNotResend() {
        TelegramDelivery tracker = tracker(null);
        AtomicInteger submissions = new AtomicInteger();
        var failure = assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(text(1, "hello"), () -> {
            submissions.incrementAndGet();
            return CompletableFuture.completedFuture(message(1, -10, true));
        }));
        assertTrue(failure.getMessage().contains("PENDING"));
        assertFalse(tracker.ready());
        assertTrue(tracker.drainConfirmed().isEmpty());
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(text(2, "other"), () -> {
            submissions.incrementAndGet();
            return CompletableFuture.completedFuture(message(2, 100, false));
        }));
        tracker.succeeded(-10, message(1, 200, false));
        tracker.succeeded(-10, message(1, 200, false));
        assertTrue(tracker.ready());
        assertEquals(List.of(200L), tracker.drainConfirmed().stream().map(m -> m.id).toList());
        assertEquals(1, submissions.get());
        assertTrue(tracker.statusPrompt().contains("CONFIRMED message_ids=[MessageKey[chatId=1, messageId=200]]"));
    }

    @Test void earlyConfirmationReturnsTheFinalId() {
        TelegramDelivery tracker = tracker(null);
        TdApi.Message result = tracker.execute(text(1, "hello"), () -> {
            tracker.succeeded(-10, message(1, 200, false));
            return CompletableFuture.completedFuture(message(1, -10, true));
        });
        assertEquals(200, result.id);
        assertEquals(1, tracker.drainConfirmed().size());
    }

    @Test void temporaryIdsAreScopedToChats() {
        TelegramDelivery tracker = tracker(null);
        tracker.succeeded(-10, message(2, 99, false));
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(text(1, "hello"),
                () -> CompletableFuture.completedFuture(message(1, -10, true))));
        assertFalse(tracker.ready());
        assertTrue(tracker.drainConfirmed().isEmpty());
        tracker.failed(1, -10, "rejected");
        assertTrue(tracker.ready());
        assertTrue(tracker.statusPrompt().contains(" FAILED "));
    }

    @Test void unknownReactionRetainsItsFutureAndBlocksFurtherWrites() {
        TelegramDelivery tracker = tracker(null);
        CompletableFuture<TdApi.Ok> response = new CompletableFuture<>();
        var failure = assertThrows(TelegramDelivery.Unavailable.class,
                () -> tracker.execute(reaction(), () -> response));
        assertTrue(failure.getMessage().contains("UNKNOWN"));
        assertFalse(response.isCancelled());
        assertFalse(tracker.ready());
        response.complete(new TdApi.Ok());
        assertTrue(tracker.ready());
        assertTrue(tracker.statusPrompt().contains(" CONFIRMED message_ids="));
    }

    @Test void failedReactionFutureNeverClaimsSuccess() {
        TelegramDelivery tracker = tracker(null);
        var failure = assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(reaction(),
                () -> CompletableFuture.failedFuture(new IllegalStateException("connection lost"))));
        assertTrue(failure.getMessage().contains("UNKNOWN"));
        assertFalse(tracker.ready());
        assertFalse(tracker.statusPrompt().contains(" CONFIRMED message_ids="));
    }

    @Test void generationChangeRejectsAnOldIntentionEvenAfterReconnect() {
        TelegramDelivery tracker = tracker(null);
        tracker.bindGeneration(tracker.generation());
        tracker.connection(false);
        tracker.connection(true);
        assertTrue(tracker.ready());
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(text(1, "stale"), () -> {
            fail("Stale intention reached TDLib");
            return null;
        }));
        tracker.clearGeneration();
        assertDoesNotThrow(tracker::requireReady);
    }

    @Test void backgroundThreadsInheritTheGenerationGuard() throws Exception {
        TelegramDelivery tracker = tracker(null);
        tracker.bindGeneration(tracker.generation());
        CompletableFuture<Void> release = new CompletableFuture<>();
        CompletableFuture<Boolean> refused = new CompletableFuture<>();
        Thread thread = Thread.ofVirtual().start(() -> {
            release.join();
            try { tracker.requireReady(); refused.complete(false); }
            catch (TelegramDelivery.Unavailable e) { refused.complete(true); }
        });
        tracker.connection(false);
        tracker.connection(true);
        release.complete(null);
        thread.join();
        assertTrue(refused.join());
    }

    @Test void journalRestoresUncertaintyAndReconcilesOnlyByReading() throws Exception {
        Path file = dir.resolve("delivery.json");
        TelegramDelivery tracker = tracker(file);
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(text(1, "private message body"),
                () -> CompletableFuture.completedFuture(message(1, -10, true))));
        assertFalse(Files.readString(file).contains("private message body"));
        TelegramDelivery restored = tracker(file);
        assertFalse(restored.ready());
        AtomicInteger reads = new AtomicInteger();
        restored.reconcile(key -> {
            reads.incrementAndGet();
            assertEquals(new TelegramDelivery.MessageKey(1, -10), key);
            return CompletableFuture.completedFuture(message(1, 200, false));
        }, key -> { throw new AssertionError("Not a story"); });
        assertEquals(1, reads.get());
        assertTrue(restored.ready());
        assertEquals(1, restored.drainConfirmed().size());
    }

    @Test void unknownWithoutIdsStaysBlockedAcrossRestart() {
        Path file = dir.resolve("delivery.json");
        TelegramDelivery tracker = tracker(file);
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(reaction(), CompletableFuture::new));
        TelegramDelivery restored = tracker(file);
        restored.reconcile(key -> { throw new AssertionError(); }, key -> { throw new AssertionError(); });
        assertFalse(restored.ready());
    }

    @Test void backgroundCheckRecoversWithoutAnOutgoingAction() throws Exception {
        Path file = dir.resolve("delivery.json");
        Files.writeString(file, "[] [null]");
        TelegramDelivery tracker = tracker(file);
        assertFalse(tracker.ready(), "extra JSON after a valid prefix must not be discarded");
        tracker.retryJournal();
        assertFalse(tracker.ready());
        assertEquals("[] [null]", Files.readString(file));
        Files.writeString(file, "[]");
        tracker.retryJournal();
        assertTrue(tracker.ready());
    }

    @Test void backgroundCheckRecoversWhenJournalBecomesWritable() throws Exception {
        Path parent = dir.resolve("journal");
        Path file = parent.resolve("delivery.json");
        TelegramDelivery tracker = tracker(file);
        Files.writeString(parent, "temporarily unavailable");
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(reaction(), () -> {
            throw new AssertionError("Action should not run");
        }));
        assertFalse(tracker.ready());
        Files.delete(parent);
        tracker.retryJournal();
        assertTrue(tracker.ready());
        assertEquals("[]", Files.readString(file));
    }

    @Test void corruptJournalPreventsSubmission() throws Exception {
        Path file = dir.resolve("delivery.json");
        Files.writeString(file, "broken");
        TelegramDelivery tracker = tracker(file);
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(reaction(), () -> {
            fail("Cannot submit without a trustworthy journal");
            return null;
        }));
    }

    @Test void failedJournalWritePreventsSubmission() throws Exception {
        Path parent = dir.resolve("not-a-directory");
        Files.writeString(parent, "file");
        TelegramDelivery tracker = tracker(parent.resolve("delivery.json"));
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(reaction(), () -> {
            fail("Write-ahead journal must succeed first");
            return null;
        }));
        assertFalse(tracker.ready());
    }

    @Test void samePhotoWithDifferentCaptionIsNotResubmitted() {
        TelegramDelivery tracker = tracker(null);
        TdApi.SendMessage send = text(1, "ignored");
        TdApi.InputMessagePhoto photo = new TdApi.InputMessagePhoto();
        photo.photo = new TdApi.InputPhoto();
        photo.photo.photo = new TdApi.InputFileLocal("/gallery/photo.jpg");
        photo.caption = new TdApi.FormattedText("first", new TdApi.TextEntity[0]);
        send.inputMessageContent = photo;
        tracker.execute(send, () -> CompletableFuture.completedFuture(message(1, 100, false)));
        photo.caption.text = "reworded";
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(send, () -> {
            fail("The file is already confirmed in this chat");
            return null;
        }));
    }

    @Test void partialForwardBatchCannotBeRepeated() {
        TelegramDelivery tracker = tracker(null);
        TdApi.ForwardMessages request = new TdApi.ForwardMessages();
        request.chatId = 1;
        request.fromChatId = 2;
        request.messageIds = new long[] {10, 20};
        TdApi.Messages result = new TdApi.Messages();
        result.messages = new TdApi.Message[] {message(1, 100, false), null};
        assertThrows(TelegramDelivery.Unavailable.class,
                () -> tracker.execute(request, () -> CompletableFuture.completedFuture(result)));
        assertTrue(tracker.ready());
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(request, () -> {
            fail("Partial success must not cause a duplicate forwarding batch");
            return null;
        }));
    }

    @Test void storyWaitsForPostSuccessOrFailure() {
        TelegramDelivery tracker = tracker(null);
        TdApi.Story story = new TdApi.Story();
        story.posterChatId = 1;
        story.id = 2_000_000_001;   // реальный yet-unsent id TDLib (положительный)
        story.isBeingPosted = true;
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(new TdApi.PostStory(),
                () -> CompletableFuture.completedFuture(story)));
        assertFalse(tracker.ready());
        TdApi.Story posted = new TdApi.Story();
        posted.posterChatId = 1;
        posted.id = 100;
        tracker.storySucceeded(2_000_000_001, posted);
        assertTrue(tracker.ready());
        assertTrue(tracker.statusPrompt().contains(" CONFIRMED message_ids="));

        TelegramDelivery failed = tracker(null);
        assertThrows(TelegramDelivery.Unavailable.class, () -> failed.execute(new TdApi.PostStory(),
                () -> CompletableFuture.completedFuture(story)));
        failed.storyFailed(1, 2_000_000_001, "not allowed");
        assertTrue(failed.ready());
        assertTrue(failed.statusPrompt().contains(" FAILED "));
    }

    @Test void editsDoNotCreateNewUnansweredReminders() {
        TelegramDelivery tracker = tracker(null);
        tracker.execute(new TdApi.EditMessageText(), () -> CompletableFuture.completedFuture(message(1, 100, false)));
        assertTrue(tracker.drainConfirmed().isEmpty());
    }

    /** Обрыв связи фиксируется и сообщается ей — иначе она выдумает разговоры за это время. */
    @Test void outageIsTrackedAndReported(@TempDir Path dir) {
        TestClock clock = new TestClock();
        TelegramDelivery d = new TelegramDelivery(dir.resolve("d.json"), clock,
                Duration.ofSeconds(1), Duration.ZERO);
        d.connection(true);
        assertEquals("", d.outageSummary(), "без обрывов рассказывать нечего");

        d.connection(false);
        assertEquals("", d.outageSummary(), "пока offline, длительность ещё не известна");

        clock.millis += 30 * 60 * 1000L;   // полчаса без связи
        d.connection(true);
        String outage = d.outageSummary();
        assertTrue(outage.contains("unreachable"), "должно сказать про недоступность: " + outage);
        assertTrue(outage.contains("30 min"), "длительность должна быть видна: " + outage);
        assertTrue(outage.contains("Nothing was sent"), "должно сказать, что ничего не ушло: " + outage);
        assertTrue(outage.contains("could not have talked"), "и что разговоров не было: " + outage);
    }

    @Test void statusPromptWarnsWhenOffline(@TempDir Path dir) {
        TelegramDelivery d = new TelegramDelivery(dir.resolve("d.json"), new TestClock(),
                Duration.ofSeconds(1), Duration.ZERO);
        d.connection(true);
        d.connection(false);
        String prompt = d.statusPrompt();
        assertTrue(prompt.contains("NOT reachable"), "она должна явно видеть, что связи нет: " + prompt);
        assertTrue(prompt.contains("did not happen"), "и что записывать об этом нельзя: " + prompt);
    }

    @Test void statusPromptIsQuietWhenOnline(@TempDir Path dir) {
        TestClock clock = new TestClock();
        TelegramDelivery d = new TelegramDelivery(dir.resolve("d.json"), clock,
                Duration.ofSeconds(1), Duration.ZERO);
        d.connection(true);
        clock.millis += 60_000;   // прошло settling — связь точно готова
        String prompt = d.statusPrompt();
        assertFalse(prompt.contains("NOT reachable"), "при связи пугать нечем: " + prompt);
        assertTrue(prompt.contains("[Telegram delivery facts]"), prompt);
    }

    @Test void forgetOutageClearsTheSummary(@TempDir Path dir) {
        TestClock clock = new TestClock();
        TelegramDelivery d = new TelegramDelivery(dir.resolve("d.json"), clock,
                Duration.ofSeconds(1), Duration.ZERO);
        d.connection(true);
        d.connection(false);
        clock.millis += 30 * 60 * 1000L;
        d.connection(true);
        assertFalse(d.outageSummary().isEmpty(), "обрыв записан");
        d.forgetOutage();
        assertEquals("", d.outageSummary(), "после forget память об обрыве стёрта");
    }

    @Test void outageIsVisibleInStatusPromptAfterReconnect(@TempDir Path dir) {
        TestClock clock = new TestClock();
        TelegramDelivery d = new TelegramDelivery(dir.resolve("d.json"), clock,
                Duration.ofSeconds(1), Duration.ZERO);
        d.connection(true);
        d.connection(false);
        clock.millis += 60_000;
        d.connection(true);
        clock.millis += 60_000;
        assertTrue(d.statusPrompt().contains("[Telegram outage]"),
                "после восстановления она должна знать, что был обрыв: " + d.statusPrompt());
    }

    @Test void interruptedWaitRecordsUnknownBeforeRestoringInterrupt() throws Exception {
        Path file = dir.resolve("delivery.json");
        var tracker = tracker(file);
        var future = new CompletableFuture<TdApi.Ok>();
        try {
            var failure = assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(reaction(), () -> {
                Thread.currentThread().interrupt();
                return future;
            }));
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(failure.getMessage().contains("UNKNOWN"), failure.getMessage());
        } finally {
            Thread.interrupted();
        }
        assertTrue(Files.readString(file).contains("UNKNOWN"));
        assertFalse(tracker(file).ready());
        future.complete(new TdApi.Ok());
        assertTrue(tracker(file).ready());
    }

    @Test void incompleteJournalIsPreservedUntilRepaired() throws Exception {
        Path file = dir.resolve("delivery.json");
        Files.writeString(file, "[{}]");
        var tracker = tracker(file);
        assertFalse(tracker.ready());
        assertThrows(TelegramDelivery.Unavailable.class, tracker::requireReady);
        assertEquals("[{}]", Files.readString(file));
        Files.writeString(file, "[]");
        assertDoesNotThrow(tracker::requireReady);
    }

    @Test void missingResponseDoesNotCountAsConfirmation() {
        var tracker = tracker(null);
        assertThrows(TelegramDelivery.Unavailable.class,
                () -> tracker.execute(reaction(), () -> CompletableFuture.completedFuture(null)));
        assertEquals(1, tracker.unresolvedCount());
        assertFalse(tracker.ready());
    }

    @Test void replacingOneTemporaryIdStillWaitsForTheRestOfTheBatch() throws Exception {
        for (boolean restore : List.of(false, true)) {
            for (boolean success : List.of(false, true)) {
                var file = dir.resolve("delivery-" + restore + "-" + success + ".json");
                var original = tracker(file);
                var request = new TdApi.ForwardMessages();
                request.chatId = 1;
                request.fromChatId = 2;
                request.messageIds = new long[] {10, 20};
                var result = new TdApi.Messages();
                result.messages = new TdApi.Message[] {message(1, -1, true), message(1, -2, true)};
                assertThrows(TelegramDelivery.Unavailable.class,
                        () -> original.execute(request, () -> CompletableFuture.completedFuture(result)));
                var delivery = restore ? tracker(file) : original;
                delivery.reconcile(key -> key.messageId() == -1
                        ? CompletableFuture.failedFuture(new it.tdlight.client.TelegramError(
                                new TdApi.Error(404, "not found")))
                        : CompletableFuture.completedFuture(message(1, -2, true)),
                        key -> { throw new AssertionError("not a story"); });
                assertFalse(delivery.ready());
                if (success) delivery.succeeded(-2, message(1, 200, false));
                else delivery.failed(1, -2, "rejected");
                assertTrue(delivery.ready());
                assertTrue(delivery.statusPrompt().contains(success ? " CONFIRMED message_ids=" : " FAILED message_ids="));
                assertTrue(tracker(file).ready());
            }
        }
    }

    @Test void reconciliationDoesNotHoldTheJournalLockDuringStoryLookup() {
        var tracker = tracker(null);
        var story = new TdApi.Story();
        story.posterChatId = 22;
        story.id = 2_000_000_001;
        story.isBeingPosted = true;
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(new TdApi.PostStory(),
                () -> CompletableFuture.completedFuture(story)));
        tracker.reconcile(key -> { throw new AssertionError(); }, key -> {
            assertFalse(Thread.holdsLock(tracker));
            var posted = new TdApi.Story();
            posted.posterChatId = 22;
            posted.id = 7;
            return CompletableFuture.completedFuture(posted);
        });
        assertTrue(tracker.ready());
    }

    @Test void synchronousLookupFailureDoesNotStarveOtherMessages() {
        var tracker = tracker(null);
        var batch = new TdApi.Messages();
        batch.messages = new TdApi.Message[]{message(1, -1, true), message(1, -2, true)};
        var request = new TdApi.ForwardMessages();
        request.chatId = 1;
        request.messageIds = new long[]{10, 20};
        assertThrows(TelegramDelivery.Unavailable.class,
                () -> tracker.execute(request, () -> CompletableFuture.completedFuture(batch)));
        tracker.reconcile(key -> {
            if (key.messageId() == -1) throw new IllegalStateException("temporary read failure");
            return CompletableFuture.completedFuture(message(1, 200, false));
        }, key -> { throw new AssertionError(); });
        assertFalse(tracker.ready());
        tracker.succeeded(-1, message(1, 100, false));
        assertTrue(tracker.ready());
        assertEquals(2, tracker.drainConfirmed().size());
    }

    @Test void journalOutageAfterSubmissionDoesNotOrphanMessageOrStory() throws Exception {
        for (boolean story : List.of(false, true)) {
            var parent = dir.resolve("store-" + story);
            var file = parent.resolve("delivery.json");
            var tracker = tracker(file);
            var response = new CompletableFuture<TdApi.Message>();
            var storyResponse = new CompletableFuture<TdApi.Story>();
            if (story) {
                assertThrows(TelegramDelivery.Unavailable.class,
                        () -> tracker.execute(new TdApi.PostStory(), () -> storyResponse));
            } else {
                assertThrows(TelegramDelivery.Unavailable.class,
                        () -> tracker.execute(text(1, "hello"), () -> response));
            }
            // TDLib принял запрос. На момент получения временного id диск недоступен.
            var backup = Files.move(parent, dir.resolve("saved-" + story));
            Files.writeString(parent, "temporarily unavailable");
            if (story) {
                var provisional = new TdApi.Story();
                provisional.posterChatId = 1;
                provisional.id = 2_000_000_001;
                provisional.isBeingPosted = true;
                storyResponse.complete(provisional);
            } else {
                response.complete(message(1, -10, true));
            }
            assertFalse(tracker.ready());
            Files.delete(parent);
            Files.move(backup, parent);
            tracker.retryJournal();
            assertFalse(tracker.ready());
            if (story) {
                var posted = new TdApi.Story();
                posted.posterChatId = 1;
                posted.id = 200;
                tracker.storySucceeded(2_000_000_001, posted);
            } else {
                tracker.succeeded(-10, message(1, 200, false));
                assertEquals(1, tracker.drainConfirmed().size());
            }
            assertTrue(tracker.ready());
            assertTrue(tracker(file).ready());
            assertTrue(tracker.statusPrompt().contains("messageId=200"));
        }
    }

    @Test void partialBatchStillReportsFailureAfterRestart() {
        var file = dir.resolve("partial.json");
        var tracker = tracker(file);
        var request = new TdApi.ForwardMessages();
        request.chatId = 1;
        request.messageIds = new long[]{10, 20};
        var batch = new TdApi.Messages();
        batch.messages = new TdApi.Message[]{null, message(1, -2, true)};
        assertThrows(TelegramDelivery.Unavailable.class,
                () -> tracker.execute(request, () -> CompletableFuture.completedFuture(batch)));
        var restored = tracker(file);
        restored.succeeded(-2, message(1, 200, false));
        assertTrue(restored.ready());
        assertTrue(restored.statusPrompt().contains(" FAILED "), restored.statusPrompt());
        assertEquals(1, restored.drainConfirmed().size());
    }

    @Test void batchFailureKnownBeforeRestartCannotBecomeSuccess() {
        var file = dir.resolve("batch.json");
        var tracker = tracker(file);
        var request = new TdApi.ForwardMessages();
        request.chatId = 1;
        request.messageIds = new long[]{10, 20};
        var batch = new TdApi.Messages();
        batch.messages = new TdApi.Message[]{message(1, -1, true), message(1, -2, true)};
        assertThrows(TelegramDelivery.Unavailable.class,
                () -> tracker.execute(request, () -> CompletableFuture.completedFuture(batch)));
        tracker.failed(1, -1, "rejected");
        var restored = tracker(file);
        restored.succeeded(-2, message(1, 200, false));
        assertTrue(restored.ready(), "The rejected item no longer needs reconciliation");
        assertTrue(restored.statusPrompt().contains(" FAILED "), restored.statusPrompt());
        assertEquals(1, restored.drainConfirmed().size());
    }

    @Test void journalPreservesBatchOrderWhenLastItemIsConfirmedFirst() {
        var tracker = tracker(dir.resolve("ordered.json"));
        var request = new TdApi.ForwardMessages();
        request.chatId = 1;
        request.messageIds = new long[]{10, 20};
        var batch = new TdApi.Messages();
        batch.messages = new TdApi.Message[]{message(1, -1, true), message(1, 200, false)};
        assertThrows(TelegramDelivery.Unavailable.class,
                () -> tracker.execute(request, () -> CompletableFuture.completedFuture(batch)));
        tracker.succeeded(-1, message(1, 100, false));
        String status = tracker.statusPrompt();
        assertTrue(status.contains("messageId=100") && status.indexOf("messageId=100") < status.indexOf("messageId=200"),
                status);
    }

    @Test void storyReconciliationNeverReportsTemporaryIdAsFinal() {
        var tracker = tracker(dir.resolve("story.json"));
        var story = new TdApi.Story();
        story.posterChatId = 22;
        story.id = 2_000_000_001;
        story.isBeingPosted = true;
        assertThrows(TelegramDelivery.Unavailable.class, () -> tracker.execute(new TdApi.PostStory(),
                () -> CompletableFuture.completedFuture(story)));
        tracker.reconcile(key -> { throw new AssertionError("not a message"); },
                key -> CompletableFuture.failedFuture(new it.tdlight.client.TelegramError(
                        new TdApi.Error(404, "not found"))));
        assertTrue(tracker.ready());
        assertTrue(tracker.statusPrompt().contains(" CONFIRMED message_ids=[]"), tracker.statusPrompt());
    }

    @Test void truncatedDuplicateAndWrongChatBatchCannotClaimFullDelivery() {
        var request = new TdApi.ForwardMessages();
        request.chatId = 1;
        request.messageIds = new long[]{10, 20};
        var confirmed = message(1, 200, false);
        for (var returned : List.of(new TdApi.Message[]{confirmed}, new TdApi.Message[]{confirmed, confirmed},
                new TdApi.Message[]{confirmed, message(2, 300, false)})) {
            var delivery = tracker(null);
            var batch = new TdApi.Messages(returned.length, returned);
            var refused = assertThrows(TelegramDelivery.Unavailable.class,
                    () -> delivery.execute(request, () -> CompletableFuture.completedFuture(batch)));
            assertTrue(refused.definitive());
            assertTrue(delivery.statusPrompt().contains(" FAILED message_ids=[MessageKey[chatId=1, messageId=200]]"));
            assertEquals(List.of(confirmed), delivery.drainConfirmed());
            assertTrue(delivery.ready());
        }
    }

    @Test void shorterAlbumStaysPartialEvenWhenItsOnlyReturnedPartSucceedsAfterRestart() {
        var file = dir.resolve("album.json");
        var delivery = tracker(file);
        var request = new TdApi.SendMessageAlbum();
        request.chatId = 1;
        request.inputMessageContents = new TdApi.InputMessageContent[]{
                new TdApi.InputMessagePhoto(), new TdApi.InputMessagePhoto()};
        var batch = new TdApi.Messages(1, new TdApi.Message[]{message(1, -3, true)});
        assertThrows(TelegramDelivery.Unavailable.class,
                () -> delivery.execute(request, () -> CompletableFuture.completedFuture(batch)));
        var restored = tracker(file);
        assertFalse(restored.ready());
        restored.succeeded(-3, message(1, 300, false));
        assertTrue(restored.ready());
        assertTrue(restored.statusPrompt().contains(" FAILED message_ids=[MessageKey[chatId=1, messageId=300]]"));
    }

    @Test void impossibleReceiptIsNotConfirmationForThisChat() {
        for (var invalid : List.of(message(2, 123, false), message(1, 0, false))) {
            var delivery = tracker(null);
            var failure = assertThrows(TelegramDelivery.Unavailable.class, () -> delivery.execute(text(1, "hi"),
                    () -> CompletableFuture.completedFuture(invalid)));
            assertTrue(failure.getMessage().contains("UNKNOWN"));
            assertTrue(delivery.drainConfirmed().isEmpty());
        }
    }
}
