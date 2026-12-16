package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

/**
 * «Свой момент» — тот, в котором человек ни разу не написал.
 * <p>
 * От этого зависит список чатов: во время порыва она видит заглохшие
 * разговоры, а не только непрочитанное. Отметка «человек писал» должна жить
 * весь момент: иначе пачка из одних порывов, пришедшая после чужого
 * сообщения, снова объявила бы момент своим — и чат с непрочитанным пропал
 * бы из списка вместе с единственной причиной, по которой она его открыла.
 * <p>
 * Пачки раскладываются по шагам вручную: каждый шаг вынимает из очереди
 * ровно то, что положил предыдущий. Так порядок «порыв → чужое → порыв»
 * воспроизводится без гонки с фоновыми потоками.
 */
class ImpulseMomentTest {

    private static ToolCall call(String name, String arguments) {
        return new ToolCall(name + arguments, "function", new ToolCall.Function(name, arguments));
    }

    @Test
    void impulseAfterAHumanMessageDoesNotReclaimTheMoment() throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        List<Boolean> seen = new CopyOnWriteArrayList<>();
        AtomicInteger probes = new AtomicInteger();
        AtomicInteger step = new AtomicInteger();
        LifeLoop[] self = new LifeLoop[1];

        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                int now = step.incrementAndGet();
                List<ToolCall> calls = new ArrayList<>();
                calls.add(call("probe", "{}"));
                if (now >= 3) {
                    calls.add(call("wait", "{\"minutes\":60}"));
                }
                Message message = new Message(Message.Role.ASSISTANT, null, calls, null, null);
                return new ChatResponse("1", "test",
                        List.of(new ChatResponse.Choice(0, message, "tool_calls")), null);
            }
        };

        Tool probe = Tool.simple("probe", "", args -> {
            int n = probes.incrementAndGet();
            seen.add(self[0].inImpulseMoment());
            // шаг 1: следом приходит чужое сообщение — момент перестаёт быть своим
            if (n == 1) {
                self[0].submit(new Notification("<notification chat_id=\"7\">\nпривет"));
            }
            // шаг 2: после чужого приходит ещё один порыв — вернуть «своё» он не может
            if (n == 2) {
                self[0].submit(new Notification("another thought of your own", new Toolbox(), true, true));
            }
            return "probed";
        });

        LifeLoop loop = new LifeLoop(model, () -> "system", 10_000, null, null, null, null,
                () -> new Toolbox(probe));
        self[0] = loop;
        loop.onMomentEnded(ended::countDown);

        // момент начинается с её собственного порыва
        loop.submit(new Notification("a thought of your own", new Toolbox(), true, true));
        try {
            loop.start();
            assertTrue(ended.await(5, TimeUnit.SECONDS), "момент должен закончиться на wait");
            assertEquals(List.of(true, false, false), seen,
                    "первый шаг — свой; после чужого сообщения момент своим уже не становится");
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(3)));
        }
    }
}
