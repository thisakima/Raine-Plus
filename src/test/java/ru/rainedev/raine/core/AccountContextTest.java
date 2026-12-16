package ru.rainedev.raine.core;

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
 * Факты, которые меняются не по её воле, обязаны доходить до контекста.
 * <p>
 * Premium кончается сам — ночью, без её участия. Раньше этого не было видно
 * вообще: спросили «у тебя премиум ещё есть?» — она ответила наугад, потому
 * что статус проверялся только внутри отдельных инструментов, а в голове у
 * неё его не было.
 */
class AccountContextTest {

    private static final class SilentModel implements LlmClient {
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

    @Test
    void accountFactsReachTheMomentContext() throws Exception {
        SilentModel model = new SilentModel();
        var loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, Toolbox::new);
        loop.accountContext(() -> "Telegram Premium: NOT active (it expired).");
        try {
            loop.start();
            assertTrue(model.asked.await(3, TimeUnit.SECONDS), "модель так и не спросили");
            String context = model.seen.get().stream()
                    .map(Message::content).filter(java.util.Objects::nonNull)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertTrue(context.contains("<your_account>"), context);
            assertTrue(context.contains("Premium: NOT active"), context);
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }

    /** Нет данных (сбой связи) — блока нет: пустой блок хуже отсутствия. */
    @Test
    void unknownAccountAddsNothing() throws Exception {
        SilentModel model = new SilentModel();
        var loop = new LifeLoop(model, () -> "system", 10000, null, null, null, null, Toolbox::new);
        loop.accountContext(() -> "");
        try {
            loop.start();
            assertTrue(model.asked.await(3, TimeUnit.SECONDS));
            String context = model.seen.get().stream()
                    .map(Message::content).filter(java.util.Objects::nonNull)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertTrue(!context.contains("<your_account>"), "неизвестно — молчим, а не врём");
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }
}