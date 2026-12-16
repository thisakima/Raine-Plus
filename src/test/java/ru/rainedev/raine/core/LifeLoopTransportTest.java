package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.LlmFailure;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

class LifeLoopTransportTest {
    @Test
    void restoredNotificationStaysOnDiskUntilTheModelProcessesIt(@TempDir Path directory) throws Exception {
        var pending = new ru.rainedev.raine.memory.PendingConversations(directory);
        pending.keepFailure("Missed notice", List.of(), "offline");
        Path file = pending.waitingFailures().getFirst();
        var notice = new Notification("Missed notice", new Toolbox(), true, false, file);
        var calls = new AtomicInteger();
        var modelRecovered = new AtomicBoolean();
        LlmClient llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[] {1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                calls.incrementAndGet();
                return modelRecovered.get()
                        ? answer("wait", "{}")
                        : new ChatResponse("1", "test", List.of(), null);
            }
        };
        var rejected = new CountDownLatch(1);
        var firstRun = new LifeLoop(llm, () -> "system", 10000, null, null, null, null, Toolbox::new);
        firstRun.onNotificationHandled(n -> pending.done(n.pendingFile()));
        firstRun.onNotificationFailed((n, error) -> rejected.countDown());
        firstRun.submit(notice);
        try {
            firstRun.start();
            assertTrue(rejected.await(3, TimeUnit.SECONDS));
            assertEquals(3, calls.get());
            assertTrue(Files.exists(file));
        } finally {
            firstRun.stop();
            assertTrue(firstRun.awaitStopped(Duration.ofSeconds(3)));
        }

        modelRecovered.set(true);
        var processed = new CountDownLatch(1);
        var secondRun = new LifeLoop(llm, () -> "system", 10000, null, null, null, null, Toolbox::new);
        secondRun.onNotificationHandled(n -> {
            pending.done(n.pendingFile());
            processed.countDown();
        });
        secondRun.submit(notice);
        try {
            secondRun.start();
            assertTrue(processed.await(3, TimeUnit.SECONDS));
            assertFalse(Files.exists(file));
        } finally {
            secondRun.stop();
            assertTrue(secondRun.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    @Test
    void resumedTransportReconsidersInterruptedNoticeWithoutReplayingStaleAction() throws Exception {
        AtomicBoolean ready = new AtomicBoolean(true);
        AtomicLong generation = new AtomicLong(1);
        AtomicInteger staleActions = new AtomicInteger(), handled = new AtomicInteger();
        CountDownLatch offlineDecision = new CountDownLatch(1), handledAfterReconnect = new CountDownLatch(1);
        var notice = new Notification("<notification chat_id=\"1\">\nAn incoming message");
        LlmClient llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[] {1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                boolean hasNotice = history.stream().anyMatch(m -> m.content() != null && m.content().contains(notice.text()));
                if (generation.get() == 1) {
                    assertTrue(hasNotice);
                    ready.set(false);
                    generation.incrementAndGet();
                    return answer("stale", "{}");
                }
                if (!ready.get()) {
                    assertFalse(hasNotice);
                    offlineDecision.countDown();
                    return answer("wait", "{\"minutes\":60}");
                }
                assertTrue(hasNotice);
                return answer("wait", "{\"minutes\":60}");
            }
        };
        var loop = new LifeLoop(llm, () -> "system", 10000, null, null, null, null,
                () -> new Toolbox(Tool.simple("stale", "", args -> { staleActions.incrementAndGet(); return "ran"; })));
        loop.transport(ready::get, generation::get, ignored -> {}, () -> "", () -> {});
        loop.onNotificationHandled(n -> {
            handled.incrementAndGet();
            if (ready.get()) handledAfterReconnect.countDown();
        });
        loop.submit(notice);
        try {
            loop.start();
            assertTrue(offlineDecision.await(3, TimeUnit.SECONDS));
            assertEquals(0, handled.get());
            generation.incrementAndGet();
            ready.set(true);
            assertTrue(handledAfterReconnect.await(3, TimeUnit.SECONDS), "Reconnect should end a long wait");
            assertEquals(1, handled.get());
            assertEquals(0, staleActions.get());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    private static ChatResponse answer(String tool, String args) {
        var call = new ToolCall("1", "function", new ToolCall.Function(tool, args));
        var message = new Message(Message.Role.ASSISTANT, null, List.of(call), null, null);
        return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
    }

    @Test
    void offlineToolsWorkAndReconnectRunsAfterTransportBecomesReady() throws Exception {
        CountDownLatch offlineAction = new CountDownLatch(1);
        CountDownLatch reconnected = new CountDownLatch(1);
        AtomicBoolean ready = new AtomicBoolean(false);
        AtomicLong generation = new AtomicLong(1);
        LlmClient llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[] {1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                var call = new ToolCall("1", "function", new ToolCall.Function("local", "{}"));
                var message = new Message(Message.Role.ASSISTANT, null, List.of(call), null, null);
                return new ChatResponse("1", "test", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };
        LifeLoop loop = new LifeLoop(llm, () -> "system", 10000, null, null, null, null,
                () -> new Toolbox(Tool.simple("local", "", args -> { offlineAction.countDown(); return "ok"; })));
        loop.transport(ready::get, generation::get, ignored -> {}, () -> "", reconnected::countDown);
        try {
            loop.start();
            assertTrue(offlineAction.await(3, TimeUnit.SECONDS), "offline local tool did not run");
            ready.set(true);
            loop.submit(new Notification("wake", new Toolbox()));
            assertTrue(reconnected.await(3, TimeUnit.SECONDS), "reconnect was skipped");
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)), "цикл обязан остановиться");
        }
    }

    @Test void failureOfAnUnrelatedOfflineRequestDoesNotStrandAChat(@TempDir Path directory) throws Exception {
        var disk = new ru.rainedev.raine.memory.PendingConversations(directory);
        var online = new AtomicBoolean();
        var handled = new CountDownLatch(1);
        var notice = new Notification("<notification chat_id=\"1\">new preview</notification>");
        var attempts = new AtomicInteger();
        LlmClient llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[]{1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                boolean included = history.stream().anyMatch(m -> m.content() != null
                        && m.content().contains("new preview"));
                if (attempts.incrementAndGet() == 1) {
                    assertFalse(included);
                    online.set(true);
                    throw new LlmFailure(400, "Unrelated offline request rejected");
                }
                assertTrue(included);
                return answer("wait", "{}");
            }
        };
        var loop = new LifeLoop(llm, () -> "system", 10000, null, null, null, null, Toolbox::new);
        loop.retryPause(Duration.ofMillis(20));
        loop.recoverNotifications(new NotificationRecovery(disk, loop));
        loop.transport(online::get, () -> 1L, ignored -> {}, () -> "", () -> {});
        loop.onNotificationHandled(n -> {
            assertEquals(notice.text(), n.text());
            disk.done(n.pendingFile());
            handled.countDown();
        });
        loop.submit(notice);
        try {
            loop.start();
            assertTrue(handled.await(3, TimeUnit.SECONDS));
            assertEquals(2, attempts.get());
            assertTrue(disk.waitingFailures().isEmpty());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(2)));
        }
    }
}
