package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.*;

class PanelRestTest {
    @Test void panelSleepSuspendsDecisionsAndInvalidatesAnInFlightAction() throws Exception {
        var sleeping = new AtomicBoolean();
        var called = new AtomicInteger();
        var acted = new AtomicInteger();
        var sleepingNow = new CountDownLatch(1);
        var processed = new CountDownLatch(1);
        var model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[]{1}; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                boolean first = called.incrementAndGet() == 1;
                if (first) {
                    sleeping.set(true);
                    sleepingNow.countDown();
                }
                var call = new ToolCall("one", "function", new ToolCall.Function(first ? "act" : "wait", "{}"));
                var message = new Message(Message.Role.ASSISTANT, "", List.of(call), null, null);
                return new ChatResponse("id", "model", List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };
        var loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null,
                () -> new Toolbox(Tool.simple("act", "", args -> { acted.incrementAndGet(); return "done"; })));
        loop.restState(sleeping::get);
        loop.onNotificationHandled(n -> processed.countDown());
        loop.submit(new Notification("message"));
        try {
            loop.start();
            assertTrue(sleepingNow.await(2, TimeUnit.SECONDS));
            assertFalse(processed.await(350, TimeUnit.MILLISECONDS));
            assertEquals(1, called.get());
            assertEquals(0, acted.get());
            sleeping.set(false);
            assertTrue(processed.await(2, TimeUnit.SECONDS));
            assertEquals(2, called.get());
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(2)));
        }
    }

    @Test void reasoningCountsTowardsTheLimitJustLikeOtherTextSentToTheModel() {
        var message = new Message(Message.Role.ASSISTANT, "abc", null, null, "xyz".repeat(100));
        assertEquals(101, LifeLoop.textTokens(List.of(message)));
    }
}
