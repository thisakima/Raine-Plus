package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

/**
 * В конфиге часто стоит чат-модель, а /audio/transcriptions её не знает и
 * отвечает «model unavailable». Тогда должен сработать рабочий транскрипционный
 * запасной путь, а не только whisper-1: на plusvibe whisper-1 есть в каталоге,
 * но этот эндпоинт его не обслуживает.
 */
class SpeechModelFallbackTest {

    private static Config.Hearing hearing(String model) {
        return new Config.Hearing(true, "http://localhost/v1", "key", model, "ru");
    }

    @Test
    void chatModelIsFollowedByWorkingTranscription() {
        var models = new SpeechToText(hearing("google/gemini-3.8-flash")).models();
        assertEquals("google/gemini-3.8-flash", models.get(0));
        assertEquals("whisper-large-v3-turbo", models.get(1), models.toString());
        assertTrue(models.contains("whisper-1"), models.toString());
    }

    @Test
    void blankModelStartsWithWorkingTranscription() {
        var models = new SpeechToText(hearing("")).models();
        assertEquals("whisper-large-v3-turbo", models.get(0));
    }

    @Test
    void whisperIsNotDuplicated() {
        var models = new SpeechToText(hearing("whisper-1")).models();
        assertEquals(1, models.stream().filter("whisper-1"::equals).count(), models.toString());
        assertEquals("whisper-1", models.get(0));
    }

    @Test
    void retryDelayCannotOverflowOrBecomeNegative() {
        assertEquals(5000, SpeechToText.retryMillis(Long.toString(Long.MAX_VALUE)));
        assertEquals(1000, SpeechToText.retryMillis("-1"));
        assertEquals(1000, SpeechToText.retryMillis("garbage"));
        assertEquals(2000, SpeechToText.retryMillis(" 2 "));
        assertEquals(0, SpeechToText.retryMillis("0"));
    }

    @Test
    void audioTypeHandlesParametersCaseAndAliases() {
        assertEquals("audio/webm", SpeechToText.audioType("Audio/WebM; codecs=opus"));
        assertEquals("audio/ogg", SpeechToText.audioType("audio/opus"));
        assertEquals("audio/wav", SpeechToText.audioType(" audio/x-wav "));
        assertEquals("audio/mpeg", SpeechToText.audioType("audio/mp3"));
        assertEquals("application/octet-stream", SpeechToText.audioType(null));
    }
}
