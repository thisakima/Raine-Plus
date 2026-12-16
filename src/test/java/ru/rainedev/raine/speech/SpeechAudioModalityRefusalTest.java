package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Шлюз отвечает 400 «нет канала, который читает аудио» на аудио-чат модели.
 * Это отказ по модальности как класс: его надо узнавать и запоминать, чтобы
 * каждое следующее видео не платило обречённый запрос. Обычные 400 (размер,
 * формат) сюда попадать не должны — они не повод навсегда отключать слух.
 */
class SpeechAudioModalityRefusalTest {

    /** Дословный ответ plusvibeapi из живого лога 23:57:37. */
    private static final String LIVE_REFUSAL = """
            {"error":{"message":"Сейчас нет доступного канала модели gemini-3.8-flash, \
            который читает аудио на входе. Повторите запрос позже или отправьте его без \
            аудио. Модели, где такой канал есть: gemini-4-argon.",\
            "type":"invalid_request_error","code":"unsupported_input_modality",\
            "modality":"audio","cause":"no_lane",\
            "request_id":"e866b7b3-b7e0-4b10-901d-32ac1260b8be"}}
            """;

    @Test
    void liveGatewayRefusalIsRecognized() {
        assertTrue(SpeechToText.isAudioModalityRefusal(LIVE_REFUSAL));
    }

    @Test
    void englishModalityRefusalIsRecognized() {
        assertTrue(SpeechToText.isAudioModalityRefusal(
                "{\"error\":{\"code\":\"unsupported_input_modality\",\"modality\":\"audio\"}}"));
    }

    @Test
    void unrelatedBadRequestIsNotAModalityRefusal() {
        assertFalse(SpeechToText.isAudioModalityRefusal(
                "{\"error\":{\"message\":\"file too large\",\"code\":\"invalid_request\"}}"));
        assertFalse(SpeechToText.isAudioModalityRefusal(
                "{\"error\":{\"message\":\"unsupported audio format\"}}"));
        assertFalse(SpeechToText.isAudioModalityRefusal(""));
        assertFalse(SpeechToText.isAudioModalityRefusal(null));
    }
}
