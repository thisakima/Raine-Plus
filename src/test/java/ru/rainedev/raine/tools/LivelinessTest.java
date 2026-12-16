package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.LowQualityException;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

class LivelinessTest {

    private final Random random = new Random(42);

    @Test
    void typingSpeedIsHumanNotSluggish() {
        // Живая печать нелинейна: короткая реплика — быстро и с разбросом,
        // длинная — с хвостом. Ровная пропорция от длины — робот.
        TypingRhythm rhythm = new TypingRhythm(random);
        Duration shortMessage = rhythm.delayFor(20);

        assertTrue(shortMessage.toMillis() >= 600 && shortMessage.toMillis() < 6000,
                "двадцать знаков — от быстрого до задумчивого, но не кап 6 с: " + shortMessage.toMillis() + " мс");
    }

    @Test
    void longerMessageTakesLongerToType() {
        TypingRhythm rhythm = new TypingRhythm(random);

        Duration shortText = rhythm.delayFor(10);
        Duration longText = rhythm.delayFor(200);

        assertTrue(longText.compareTo(shortText) > 0, shortText + " против " + longText);
    }

    @Test
    void delayIsTypingNotPondering() {
        TypingRhythm rhythm = new TypingRhythm(random);

        // пауза изображает набор текста, а не задумчивость
        assertTrue(rhythm.delayFor(50).compareTo(Duration.ofSeconds(7)) < 0);
    }

    @Test
    void delayIsCappedForVeryLongMessages() {
        TypingRhythm rhythm = new TypingRhythm(random);
        rhythm.delayFor(1);

        assertTrue(rhythm.delayFor(100_000).compareTo(Duration.ofSeconds(7)) < 0);
    }

    /**
     * Место и состояние должны складываться, а не подменять друг друга.
     * Раньше RaineApp вызывал speedFactor(настроение), и тот затирал
     * контекстный множитель: на паре она печатала как вечером дома.
     */
    @Test
    void placeAndMoodMultiplyInsteadOfOverwriting() {
        TypingRhythm rhythm = new TypingRhythm(random);

        rhythm.contextFactor(() -> 0.5);
        assertEquals(0.5, rhythm.factor(), 1e-9, "только контекст");

        rhythm.speedFactor(() -> 0.8);
        assertEquals(0.4, rhythm.factor(), 1e-9, "оба множителя перемножаются");

        // и в сумме всё равно держатся в человеческих пределах
        rhythm.contextFactor(() -> 0.1);
        rhythm.speedFactor(() -> 0.1);
        assertEquals(0.1, rhythm.factor(), 1e-9, "нижняя граница");
    }

    @Test
    void tirednessSlowsTypingDown() {
        TypingRhythm brisk = new TypingRhythm(random);
        brisk.contextFactor(() -> 1.0);
        brisk.speedFactor(() -> 1.25);

        TypingRhythm sleepy = new TypingRhythm(random);
        sleepy.contextFactor(() -> 1.0);
        sleepy.speedFactor(() -> 0.7);

        // короткая реплика: длинная упёрлась бы в потолок паузы и разницы не было бы
        long briskTotal = 0;
        long sleepyTotal = 0;
        for (int i = 0; i < 40; i++) {
            briskTotal += brisk.delayFor(30).toMillis();
            sleepyTotal += sleepy.delayFor(30).toMillis();
        }
        assertTrue(sleepyTotal > briskTotal, "сонная набирает медленнее: " + sleepyTotal + " vs " + briskTotal);
    }

    /** Похожесть задаётся вручную: одинаковый текст — одинаковый вектор. */
    private record VectorsByText(Map<String, double[]> vectors) implements LlmClient {
    @Override public String modelName() { return "test-model"; }
        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            throw new UnsupportedOperationException();
        }

        @Override
        public double[] embedding(String input) {
            return vectors.getOrDefault(input, new double[] {0, 0, 1});
        }
    }

}
