package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.memory.Diary;

/**
 * Когда Telegram недоступен, она всё равно живёт свой день: фото, дневник,
 * браузер, мысли. Telegram-действия отсекаются на уровне инструментов, а
 * всё остальное работает как обычно. Без этого она при обрыве замирала
 * целиком — как будто отключили не мессенджер, а жизнь.
 */
class OfflineLifeTest {

    private static final LlmClient UNUSED = new LlmClient() {
            @Override public String modelName() { return "test-model"; }
        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            throw new UnsupportedOperationException();
        }

        @Override
        public double[] embedding(String input) {
            return new double[] {1};
        }
    };

    /** Модель, которая сразу заканчивает момент: порыв обработан без следа. */
    private static final LlmClient FINISHING = new LlmClient() {
        @Override public String modelName() { return "test-model"; }
        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            Message message = new Message(Message.Role.ASSISTANT, "", List.of(
                    new ru.rainedev.raine.llm.ToolCall("call_wait", "function",
                            new ru.rainedev.raine.llm.ToolCall.Function("wait", "{}"))), null, null);
            return new ChatResponse("id", "test",
                    List.of(new ChatResponse.Choice(0, message, "tool_calls")),
                    new ChatResponse.Usage(10, 0, 10));
        }

        @Override
        public double[] embedding(String input) {
            return new double[] {1};
        }
    };

    private static NotificationLoop loop() {
        return new NotificationLoop(UNUSED, () -> "промпт", new Toolbox(), 40_000);
    }

    private static NotificationLoop loop(LlmClient llm) {
        return new NotificationLoop(llm, () -> "промпт", new Toolbox(), 40_000);
    }

    /** Транспорт недоступен, но offline_life включён — цикл продолжает работать. */
    @Test
    void withOfflineLifeSheLivesWithoutTelegram() {
        NotificationLoop loop = loop();
        // доступность транспорта выключена
        loop.transport(() -> false, () -> 1L, g -> {}, () -> "", () -> {});
        loop.offlineLife(true);

        // её собственный порыв принимается
        Notification impulse = new Notification("живу день без сети", new Toolbox()).asImpulse();
        loop.submit(impulse);
        assertEquals(1, loop.queued(), "порыв попал в очередь");
        assertTrue(loop.acceptsImpulses(), "при offline_life=true она всё ещё может действовать");
    }

    /**
     * Входящие сообщения во время обрыва не копятся в очереди: при возврате
     * связи они всё равно устарели бы. Она отвечает только на новые, а не залпом.
     * <p>
     * Отбрасывание происходит в {@code pollOwnImpulse()}, когда цикл реально
     * берёт уведомление из очереди. До этого момента оба уведомления могут
     * лежать рядом — это нормально, важно что входящее никогда не будет
     * обработано.
     */
    @Test
    void incomingMessagesDuringOutageAreNotProcessed() throws Exception {
        NotificationLoop loop = loop(FINISHING);
        List<Notification> discarded = new java.util.concurrent.CopyOnWriteArrayList<>();
        loop.onNotificationDiscarded(discarded::add);
        loop.transport(() -> false, () -> 1L, g -> {}, () -> "", () -> {});
        loop.offlineLife(true);

        Notification incoming = new Notification("сообщение во время обрыва", new Toolbox());
        Notification impulse = new Notification("сфоткать", new Toolbox()).asImpulse();
        loop.submit(incoming);
        loop.submit(impulse);

        // цикл реально работает: pollOwnImpulse выбрасывает входящие мимо модели
        Thread worker = Thread.ofVirtual().start(loop::run);
        try {
            long deadline = System.currentTimeMillis() + 5000;
            while (discarded.stream().noneMatch(n -> !n.impulse()) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
        } finally {
            loop.stop();
            assertTrue(loop.awaitStopped(Duration.ofSeconds(2)), "цикл останавливается");
            worker.join();
        }

        // инвариант этого теста — судьба ВХОДЯЩИХ: при обрыве отброшены, а не
        // скопились и не выстрелили залпом при возврате связи. Дальнейшая
        // судьба порыва (транспортный abort в process) — отдельный механизм
        List<Notification> discardedIncoming =
                discarded.stream().filter(n -> !n.impulse()).toList();
        assertEquals(List.of(incoming), discardedIncoming,
                "входящее при обрыве отброшено ровно один раз");
    }

    /** Жизнь без Telegram безусловна: офлайн-флаг больше не останавливает цикл. */
    @Test
    void lifeWithoutTelegramIsUnconditional(@TempDir Path dir) {
        NotificationLoop loop = loop();
        loop.transport(() -> false, () -> 1L, g -> {}, () -> "", () -> {});
        loop.offlineLife(false); // совместимость: значение игнорируется

        assertTrue(loop.acceptsImpulses(),
                "без сети она всё равно живёт свой день — цикл не стоит");
        assertEquals(0, loop.queued());
    }

    /** acceptsImpulses(): жизнь без Telegram безусловна в обоих режимах. */
    @Test
    void acceptsImpulsesWorksInBothModes() {
        NotificationLoop loop = loop();
        // онлайн, generation совпадает
        loop.transport(() -> true, () -> Long.MIN_VALUE, g -> {}, () -> "", () -> {});
        assertTrue(loop.acceptsImpulses(), "при совпадении generation она доступна");

        // оффлайн: флаг больше не решает — жизнь продолжается в любом случае
        loop.transport(() -> false, () -> 2L, g -> {}, () -> "", () -> {});
        loop.offlineLife(true);
        assertTrue(loop.acceptsImpulses(), "без связи она всё равно может действовать");

        loop.offlineLife(false); // совместимость: игнорируется
        assertTrue(loop.acceptsImpulses(), "без флага она тоже не стоит — жизнь безусловна");
    }
}
