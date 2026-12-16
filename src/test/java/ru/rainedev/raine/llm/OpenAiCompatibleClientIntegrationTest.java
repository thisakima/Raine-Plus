package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

/**
 * Ходит в настоящий эндпоинт и тратит токены, поэтому по умолчанию исключён.
 * Запуск: ./gradlew integrationTest
 */
@Tag("integration")
class OpenAiCompatibleClientIntegrationTest {

    private final LlmClient client = testClient();

    private static LlmClient testClient() {
        // Явно выбранная заглушка не должна зависеть от рабочего каталога
        // Gradle, читать ключи пользователя или наследовать адрес эмбеддингов.
        String endpoint = System.getenv("RAINE_TEST_LLM_URL");
        if (endpoint != null) {
            if (endpoint.isBlank()) throw new IllegalArgumentException("RAINE_TEST_LLM_URL is empty");
            return new OpenAiCompatibleClient(new Config.Llm(endpoint, "local-chat", "test", 0),
                    new Config.Embedding(endpoint, "test", "local-vector"));
        }
        var config = Config.load(Config.defaultFile(), false);
        return new OpenAiCompatibleClient(config.llm(), config.embedding());
    }

    @Test
    void callsToolInsteadOfAnsweringWithText() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ArrayNode tools = (ArrayNode) mapper.readTree("""
                [{
                  "type": "function",
                  "function": {
                    "name": "send_telegram_message",
                    "description": "Отправляет сообщение собеседнику.",
                    "parameters": {
                      "type": "object",
                      "properties": {
                        "text": {"type": "string", "description": "Текст сообщения"}
                      },
                      "required": ["text"]
                    }
                  }
                }]""");

        ChatResponse response = client.chat(
                "Ты общаешься исключительно вызовом инструментов. Обычный текст никто не увидит.",
                List.of(Message.user("Тебе написали: «привет!». Ответь собеседнику.")),
                tools);

        assertFalse(response.toolCalls().isEmpty(), "модель обязана вызвать инструмент, а не писать текстом");
        assertEquals("send_telegram_message", response.toolCalls().getFirst().name());
        assertTrue(response.totalTokens() > 0, "эндпоинт должен сообщать расход токенов");
    }

    @Test
    void returnsEmbeddingVector() {
        double[] vector = client.embedding("проверка связи");

        assertTrue(vector.length > 100, "вектор подозрительно короткий: " + vector.length);
    }
}
