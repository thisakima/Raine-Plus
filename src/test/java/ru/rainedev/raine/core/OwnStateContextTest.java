package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Она должна знать, что происходит с её аккаунтом и в её браузере.
 * <p>
 * Не «догадаться, если спросят», а видеть это в контексте каждого момента —
 * как человек за компьютером видит свою вкладку и помнит, что у него кончилась
 * подписка. Раньше этих данных не было вовсе, и на прямой вопрос она отвечала
 * первым правдоподобным («премиум на месте»), хотя он кончился утром.
 */
class OwnStateContextTest {

    private static final class Silent implements LlmClient {
        final AtomicReference<List<Message>> seen = new AtomicReference<>();
        private final CountDownLatch asked = new CountDownLatch(1);

        @Override public String modelName() { return "test"; }
        @Override public double[] embedding(String input) { return new double[] {1}; }

        @Override
        public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
            seen.set(List.copyOf(history));
            asked.countDown();
            var wait = new ToolCall("1", "function", new ToolCall.Function("wait", "{}"));
            return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0,
                    new Message(Message.Role.ASSISTANT, null, List.of(wait), null, null), "tool_calls")), null);
        }
    }

    private static String joined(List<Message> history) {
        return history.stream().map(Message::content).filter(java.util.Objects::nonNull)
                .reduce("", (a, b) -> a + "\n" + b);
    }

    @Test
    void accountAndBrowserStateReachTheMoment() throws Exception {
        Silent model = new Silent();
        var loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, Toolbox::new);
        loop.accountContext(() -> "Telegram Premium: NOT active (it expired).");
        loop.browser(() -> "In your browser the last page you had open: \"Лента\" (vk.com/feed).");
        try {
            loop.start();
            assertTrue(model.asked.await(3, TimeUnit.SECONDS));
            String context = joined(model.seen.get());
            assertTrue(context.contains("<your_account>"), context);
            assertTrue(context.contains("Premium: NOT active"), context);
            assertTrue(context.contains("<your_browser>"), context);
            assertTrue(context.contains("vk.com/feed"), context);
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    /** Неизвестно — молчим: пустой блок только сбивает. */
    @Test
    void unknownStateAddsNoEmptyBlocks() throws Exception {
        Silent model = new Silent();
        var loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, Toolbox::new);
        try {
            loop.start();
            assertTrue(model.asked.await(3, TimeUnit.SECONDS));
            String context = joined(model.seen.get());
            assertFalse(context.contains("<your_account>"), context);
            assertFalse(context.contains("<your_browser>"), context);
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }
}