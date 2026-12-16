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
}
