package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.llm.*;
import ru.rainedev.raine.memory.PendingConversations;
import ru.rainedev.raine.memory.DeferredReplies;
import ru.rainedev.raine.memory.PendingReplies;
import ru.rainedev.raine.memory.ReplyReminder;

class NotificationRecoveryTest {
    @Test void networkRecoveryKeepsOneDurableCopyAndNeedsNoRestart(@TempDir Path dir) throws Exception {
        var disk = new PendingConversations(dir);
        var attempts = new AtomicInteger();
        var finished = new CountDownLatch(1);
        var llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[]{1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                int attempt = attempts.incrementAndGet();
                assertEquals(1, history.stream().filter(m -> m.content().contains("missed")).count());
                if (attempt > 1) assertEquals(1, disk.waitingFailures().size());
                if (attempt < 3) throw new UncheckedIOException(new IOException("offline"));
                var wait = new ToolCall("w", "function", new ToolCall.Function("wait", "{}"));
                var response = new Message(Message.Role.ASSISTANT, "", List.of(wait), null, null);
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, response, "tool_calls")), null);
            }
        };
        var loop = new LifeLoop(llm, () -> "system", 10000, null, null, null, null, Toolbox::new);
        var recovery = new NotificationRecovery(disk, loop);
        loop.retryPause(Duration.ofMillis(20));
        loop.recoverNotifications(recovery);
        loop.onNotificationHandled(notice -> {
            disk.done(notice.pendingFile());
            finished.countDown();
        });
        loop.submit(new Notification("missed"));
        try {
            loop.start();
            assertTrue(finished.await(4, TimeUnit.SECONDS));
            assertEquals(3, attempts.get());
            assertTrue(disk.waitingFailures().isEmpty());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(2)));
        }
        assertEquals(1, loop.context().stream()
                .filter(m -> m.content() != null && m.content().contains("missed")).count(),
                "Repeated network failures must not invent multiple incoming events");
    }

    @Test void confirmedResultsRemainVisibleAfterTheNextRequestFails(@TempDir Path dir) throws Exception {
        var disk = new PendingConversations(dir);
        var attempts = new AtomicInteger();
        var actions = new AtomicInteger();
        var finished = new CountDownLatch(1);
        var llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[]{1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                int attempt = attempts.incrementAndGet();
                if (attempt == 2) throw new UncheckedIOException(new IOException("offline"));
                boolean confirmed = history.stream().anyMatch(m -> m.content() != null
                        && m.content().contains("saved record 987"));
                var call = new ToolCall("id", "function", new ToolCall.Function(confirmed ? "wait" : "record", "{}"));
                var response = new Message(Message.Role.ASSISTANT, "", List.of(call), null, null);
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, response, "tool_calls")), null);
            }
        };
        var loop = new LifeLoop(llm, () -> "system", 10000, null, null, null, null,
                () -> new Toolbox(Tool.simple("record", "", args -> {
                    actions.incrementAndGet();
                    return "saved record 987";
                })));
        var recovery = new NotificationRecovery(disk, loop);
        loop.retryPause(Duration.ofMillis(20));
        loop.recoverNotifications(recovery);
        loop.onNotificationHandled(notice -> {
            disk.done(notice.pendingFile());
            finished.countDown();
        });
        loop.submit(new Notification("save a record"));
        try {
            loop.start();
            assertTrue(finished.await(4, TimeUnit.SECONDS));
            assertEquals(1, actions.get());
            assertEquals(3, attempts.get());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(2)));
        }
    }

    @Test void overflowIsRecoveredButPermanentErrorsAreNotRetriedInALoop(@TempDir Path dir) {
        var disk = new PendingConversations(dir);
        var loop = new LifeLoop(null, () -> "system", 10000, null, null, null, null, Toolbox::new);
        var recovery = new NotificationRecovery(disk, loop);
        loop.recoverNotifications(recovery);
        for (int i = 0; i < 201; i++) loop.submit(new Notification("notice " + i));
        recovery.failed(new Notification("permanent"), new LlmFailure(400, "bad request"));
        recovery.replay();
        assertEquals(200, loop.queued());
        loop.discardMatching("notice 0");
        recovery.replay();
        recovery.replay();
        assertEquals(200, loop.queued());
        assertEquals(1, loop.notifications().stream().filter(n -> "notice 200".equals(n.text())).count());
        assertTrue(loop.notifications().stream().noneMatch(n -> "permanent".equals(n.text())));
        assertEquals(2, disk.waitingFailures().size());
    }

    @Test void delayedPreviewCannotReplaceNewLiveMessage(@TempDir Path dir) throws Exception {
        var disk = new PendingConversations(dir);
        String tag = "<notification chat_id=\"42\">\n";
        disk.keepFailure(tag + "old", List.of(), "offline", false, false);
        var file = disk.waitingFailures().getFirst();
        var loop = new LifeLoop(null, () -> "system", 10000, null, null, null, null, Toolbox::new);
        var recovery = new NotificationRecovery(disk, loop);
        loop.onNotificationHandled(n -> disk.done(n.pendingFile()));
        loop.submit(new Notification(tag + "new"));
        recovery.replay();
        assertEquals(List.of(tag + "new"), loop.notifications().stream().map(Notification::text).toList());
        assertFalse(Files.exists(file));
    }

    @Test void aDelayedPreviewFromTheNextBatchCannotReopenAnAlreadyHandledChat(@TempDir Path dir) throws Exception {
        var disk = new PendingConversations(dir);
        String tag = "<notification chat_id=\"42\">\n";
        for (int i = 0; i < 20; i++) disk.keepFailure("other " + i, List.of(), "offline");
        Path last = disk.keepFailure(tag + "old", List.of(), "offline", false, false);
        Files.move(last, last.resolveSibling("zz-last.json"));
        var loop = new LifeLoop(null, () -> "system", 10000, null, null, null, null, Toolbox::new);
        var recovery = new NotificationRecovery(disk, loop);
        loop.onNotificationHandled(n -> disk.done(n.pendingFile()));
        loop.recoverNotifications(recovery);
        loop.submit(new Notification(tag + "new"));
        recovery.replay();
        assertEquals(1, loop.discardMatching(tag));
        recovery.replay();
        assertTrue(loop.notifications().stream().noneMatch(n -> n.text().startsWith(tag)));
        assertEquals(20, disk.waitingFailures().size());
    }

    @Test void afterAnOutageOnlyStillRelevantRemindersReachTheModel(@TempDir Path dir) throws Exception {
        var disk = new PendingConversations(dir.resolve("pending"));
        var pending = new PendingReplies(dir.resolve("unanswered"));
        var deferred = new DeferredReplies(dir.resolve("deferred"));
        pending.markSent(1, "friend", "привет");
        var sent = pending.stale(0).getFirst();
        deferred.defer(2, "friend", "check in", 0);
        var due = deferred.due(0).getFirst();
        var before = new LifeLoop(null, () -> "system", 10000, null, null, null, null, Toolbox::new);
        var recovery = new NotificationRecovery(disk, before);
        var outage = new LlmFailure(402, "balance");
        recovery.failed(Notification.reminder("obsolete reminder",
                new ReplyReminder(ReplyReminder.Kind.UNANSWERED, 1, sent.atMillis())), outage);
        recovery.failed(Notification.reminder("valid reminder",
                new ReplyReminder(ReplyReminder.Kind.DEFERRED, 2, due.atMillis())), outage);
        assertEquals(2, disk.waitingFailures().size());
        pending.markAnswered(1);
        var restored = new PendingReplies(dir.resolve("unanswered"));
        var scheduled = new DeferredReplies(dir.resolve("deferred"));
        var seen = new java.util.concurrent.atomic.AtomicReference<String>();
        var handled = new CountDownLatch(2);
        var model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                seen.set(history.toString());
                var wait = new ToolCall("w", "function", new ToolCall.Function("wait", "{}"));
                var m = new Message(Message.Role.ASSISTANT, "", List.of(wait), null, null);
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, m, "tool_calls")), null);
            }
        };
        var loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, Toolbox::new);
        loop.currentReminder(r -> r.current(scheduled, restored));
        loop.recoverNotifications(new NotificationRecovery(disk, loop));
        loop.onNotificationHandled(n -> {
            disk.done(n.pendingFile());
            handled.countDown();
        });
        try {
            loop.start();
            assertTrue(handled.await(3, TimeUnit.SECONDS));
            assertTrue(seen.get().contains("valid reminder"));
            assertFalse(seen.get().contains("obsolete reminder"));
            assertTrue(disk.waitingFailures().isEmpty());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(2)));
        }
    }

    @Test void severalEmptyResponsesDoNotStrandAnIncomingMessageUntilRestart(@TempDir Path dir) throws Exception {
        var disk = new PendingConversations(dir);
        var attempts = new AtomicInteger();
        var finished = new CountDownLatch(1);
        var llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[]{1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                int n = attempts.incrementAndGet();
                var wait = new ToolCall("w", "function", new ToolCall.Function("wait", "{}"));
                var reply = new Message(Message.Role.ASSISTANT, "", n < 4 ? List.of() : List.of(wait), null, null);
                if (n == 4) {
                    assertEquals(1, disk.waitingFailures().size());
                    assertEquals(1, history.stream().filter(m -> m.content() != null
                            && m.content().contains("recover-blank")).count());
                }
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, reply,
                        n < 4 ? "stop" : "tool_calls")), null);
            }
        };
        var loop = new LifeLoop(llm, () -> "system", 10000, null, null, null, null, Toolbox::new);
        loop.retryPause(Duration.ofMillis(20));
        loop.recoverNotifications(new NotificationRecovery(disk, loop));
        loop.onNotificationHandled(notice -> {
            disk.done(notice.pendingFile());
            finished.countDown();
        });
        loop.submit(new Notification("recover-blank"));
        try {
            loop.start();
            assertTrue(finished.await(4, TimeUnit.SECONDS));
            assertEquals(4, attempts.get());
            assertTrue(disk.waitingFailures().isEmpty());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(2)));
        }
    }
}
