package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.memory.PendingConversations;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

class GracefulStopTest {

    /** Модель, которая отвечает долго — как настоящая. */
    private record SlowLlm(CountDownLatch started, Duration thinking) implements LlmClient {
    @Override public String modelName() { return "test-model"; }
        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            started.countDown();
            try {
                Thread.sleep(thinking);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Message answer = new Message(Message.Role.ASSISTANT, null,
                    List.of(new ToolCall("1", "function", new ToolCall.Function("wait", "{}"))), null, null);
            return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, answer, "stop")),
                    ChatResponse.Usage.EMPTY);
        }

        @Override
        public double[] embedding(String input) {
            return new double[] {1};
        }
    }

    private static Toolbox finishing() {
        return new Toolbox(Tool.simple("wait", "", arguments -> "ok"));
    }

    @Test
    void startedTurnIsAllowedToFinish() throws InterruptedException {
        // оборвать посреди хода — значит потерять разговор целиком:
        // он живёт в памяти до самой записи в дневник
        CountDownLatch thinking = new CountDownLatch(1);
        NotificationLoop loop = new NotificationLoop(
                new SlowLlm(thinking, Duration.ofMillis(300)), () -> "промпт", finishing(), 40_000);
        loop.idleCheck(Duration.ofMillis(20));

        Thread brain = Thread.ofVirtual().start(loop::run);
        loop.submit(new Notification("сообщение", finishing()));
        assertTrue(thinking.await(2, TimeUnit.SECONDS), "ход должен начаться");

        loop.stop();

        assertTrue(loop.awaitStopped(Duration.ofSeconds(5)), "должна закончить сама");
        assertTrue(loop.context().size() >= 2, "сказанное за ход остаётся на месте — его ещё сохранять");
        brain.interrupt();
    }

    @Test
    void stopWakesHerFromSilence() {
        NotificationLoop loop = new NotificationLoop(
                new SlowLlm(new CountDownLatch(1), Duration.ZERO), () -> "промпт", finishing(), 40_000);
        loop.idleCheck(Duration.ofMinutes(10));   // в тишине она ждала бы очень долго

        Thread brain = Thread.ofVirtual().start(loop::run);
        loop.stop();

        assertTrue(loop.awaitStopped(Duration.ofSeconds(5)), "ожидание должно прерваться сразу");
        brain.interrupt();
    }

    @Test
    void shutdownPersistsBothCurrentAndQueuedNotifications(@TempDir java.nio.file.Path dir)
            throws InterruptedException {
        var pending = new PendingConversations(dir);
        var thinking = new CountDownLatch(1);
        var loop = new LifeLoop(new SlowLlm(thinking, Duration.ofMinutes(1)), () -> "system", 40000,
                null, null, null, null, GracefulStopTest::finishing);
        loop.onNotificationFailed((n, error) -> pending.keepFailure(n.text(), List.of(), error.getMessage()));
        loop.submit(new Notification("current"));
        loop.start();
        try {
            assertTrue(thinking.await(3, TimeUnit.SECONDS));
            loop.submit(new Notification("queued"));
        } finally {
            loop.stop();
        }
        assertTrue(loop.awaitStopped(Duration.ofSeconds(5)));
        loop.submitFirst(new Notification("urgent"));
        loop.submit(new Notification("late"));
        assertFalse(loop.trySubmit(new Notification("already on disk")));
        assertEquals(List.of("current", "late", "queued", "urgent"),
                pending.waitingFailures().stream().map(path -> pending.readFailure(path).orElseThrow().notification())
                        .sorted().toList());
        assertEquals(0, loop.queued());
    }

    @Test
    void replayDoesNotReplaceOrDuplicateFilesWhenFull() {
        var loop = new LifeLoop(null, () -> "system", 40000, null, null, null, null, Toolbox::new);
        var failed = new java.util.ArrayList<String>();
        loop.onNotificationFailed((n, error) -> failed.add(n.text()));
        for (int i = 0; i < 200; i++) loop.submit(new Notification("item" + i));
        assertFalse(loop.trySubmit(new Notification("replay")));
        assertTrue(failed.isEmpty());
        loop.submitFirst(new Notification("urgent"));
        assertEquals(List.of("item199"), failed);
        loop.stop();
        loop.shutdown();
        assertEquals(201, failed.size());
        assertEquals("urgent", failed.get(1));
    }
}
