package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

class BrowserAudioTranscriptionTest {
    /**
     * Звук, который не считается тишиной: детектор отсекает цифровые нули до
     * запроса к модели, поэтому тестам нужен настоящий ненулевой сигнал.
     */
    private static byte[] audible() {
        var data = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < 16_000; i++) {
            short s = (short) (8000 * Math.sin(2 * Math.PI * 220 * i / 16_000));
            data.write(s & 0xFF);
            data.write((s >> 8) & 0xFF);
        }
        byte[] pcm = data.toByteArray();
        var out = java.nio.ByteBuffer.allocate(44 + pcm.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + pcm.length);
        out.put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(16_000).putInt(32_000).putShort((short) 2).putShort((short) 16);
        out.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(pcm.length);
        out.put(pcm);
        return out.array();
    }

    @Test
    void geminiReceivesBase64AudioInChat() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = "{\"choices\":[{\"message\":{\"content\":\"a person speaks\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var config = new Config.Hearing(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "key", "google/gemini-3.8-flash", "ru");
            assertEquals("a person speaks", new SpeechToText(config).listen(audible(), "browser.wav", "audio/wav").orElseThrow());
            var part = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.get()).path("messages").get(0).path("content").get(1);
            assertEquals("input_audio", part.path("type").asText());
            assertTrue(part.path("input_audio").path("data").asText().startsWith("UklGRi"),
                    "WAV должен уйти base64 (RIFF в начале)");
            assertEquals("wav", part.path("input_audio").path("format").asText());
        } finally { server.stop(0); }
    }

    @Test
    void qwenOmniReceivesShortAudioAnalysisRequestWithoutThinking() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = ("{\"choices\":[{\"message\":{\"content\":\"Музыка, спокойный голос, мягкая интонация\"}}],"
                    + "\"usage\":{\"prompt_tokens\":200,\"prompt_tokens_details\":{\"audio_tokens\":120}}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var config = new Config.Hearing(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "key", "qwen3.8-omni-flash", "ru");
            var result = new SpeechToText(config).listenDetailed(audible(), "browser.wav", "audio/wav").orElseThrow();
            assertTrue(result.audioUnderstanding());
            assertEquals("qwen3.8-omni-flash", result.model());
            var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.get());
            assertEquals("none", root.path("reasoning_effort").asText());
            // предел ответа: пересказ звука ролика длиннее короткой реплики,
            // 512 токенов обрывали длинную речь на середине
            assertEquals(2048, root.path("max_tokens").asInt());
            assertEquals("input_audio", root.path("messages").get(0).path("content").get(1).path("type").asText());
            assertEquals("wav", root.path("messages").get(0).path("content").get(1).path("input_audio").path("format").asText());
        } finally { server.stop(0); }
    }
    @Test
    void sendsInMemoryWebmToTranscriptionEndpoint() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/v1/audio/transcriptions", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            byte[] reply = "{\"text\":\"hello from video\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var config = new Config.Hearing(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "key", "whisper-1", "en");
            var hearing = new SpeechToText(config);
            assertEquals("hello from video", hearing.listen(audible(), "browser.webm", "audio/webm").orElseThrow());
            assertTrue(body.get().contains("filename=\"browser.webm\""));
            assertTrue(body.get().contains("Content-Type: audio/webm"));
            assertTrue(body.get().contains("whisper-1"));
        } finally {
            server.stop(0);
        }
    }

    /**
     * Модель, которая не принимает аудио, не должна выдавать выдумку за услышанное.
     * <p>
     * gemini-3.1-flash-lite на этом шлюзе отвечает 200, но звук молча
     * выбрасывает: на чистой тишине «слышит женский голос», на реальной речи
     * не разбирает ни слова. Признак — audio_tokens=0 в usage при отправленном
     * аудио. Такой ответ обязан считаться отказом и уходить в whisper.
     */
    @Test
    void audioDroppedByModelFallsBackToTranscription() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] reply = ("{\"choices\":[{\"message\":{\"content\":"
                    + "\"Russian speech is heard, spoken by a female voice\"}}],"
                    + "\"usage\":{\"prompt_tokens\":191,\"prompt_tokens_details\":{\"audio_tokens\":0}}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.createContext("/v1/audio/transcriptions", exchange -> {
            byte[] reply = "{\"text\":\"привет как дела\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var config = new Config.Hearing(true,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "key", "gemini-3.1-flash-lite", "ru");
            String heard = new SpeechToText(config)
                    .listen(audible(), "clip.wav", "audio/wav")
                    .orElseThrow();
            assertEquals("привет как дела", heard,
                    "выдумка модели без аудио не должна попасть в разговор");
        } finally {
            server.stop(0);
        }
    }

    /** Когда аудио действительно принято (audio_tokens > 0), ответ берётся как есть. */
    @Test
    void realAudioAnswerIsKept() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] reply = ("{\"choices\":[{\"message\":{\"content\":\"привет как дела\"}}],"
                    + "\"usage\":{\"prompt_tokens\":200,\"prompt_tokens_details\":{\"audio_tokens\":85}}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var config = new Config.Hearing(true,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "key", "gemini-3.8-flash", "ru");
            assertEquals("привет как дела", new SpeechToText(config)
                    .listen(audible(), "clip.wav", "audio/wav").orElseThrow());
        } finally {
            server.stop(0);
        }
    }

    @Test void noSpeechIsAResultAndDoesNotTriggerMoreGuesses() throws Exception {
        checkResponses("whisper-1", 200, "{\"text\":\"  \"}", 1, null, false);
    }

    @Test void blockedAudioKeyIsNotRetriedAcrossModelsOrClips() throws Exception {
        checkResponses("gemini", 402, "payment required", 1, null, true);
        checkResponses("whisper-1", 401, "bad key", 1, null, true);
        checkResponses("whisper-1", 200,
                "{\"error\":{\"type\":\"insufficient_quota\"},\"text\":\"false\"}", 1, null, true);
    }

    @Test void partialOrInvalidAudioIsNeverAcceptedAsHeardSpeech() throws Exception {
        for (String message : java.util.List.of(
                "{\"finish_reason\":\"cancelled\",\"message\":{\"content\":\"partial\"}}",
                "{\"message\":{\"role\":\"user\",\"content\":\"prompt\"}}",
                "{\"message\":{\"refusal\":\"denied\",\"content\":\"fragment\"}}")) {
            checkResponses("gemini", 200, "{\"choices\":[" + message + "]}", 2, "heard words", false);
        }
        checkResponses("whisper-1", 200, "{\"text\":42}", 2, "heard words", false);
    }

    private static void checkResponses(String model, int status, String first, int expectedRequests,
                                       String expectedText, boolean repeat) throws Exception {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            boolean initial = requests.incrementAndGet() == 1;
            exchange.getRequestBody().readAllBytes();
            byte[] reply = (initial ? first : "{\"text\":\"heard words\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(initial ? status : 200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var hearing = new SpeechToText(new Config.Hearing(true,
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "key", model, "en"));
            assertEquals(expectedText, hearing.listen(audible(), "clip.wav", "audio/wav").orElse(null));
            if (repeat) assertTrue(hearing.listen(audible(), "other.wav", "audio/wav").isEmpty());
            assertEquals(expectedRequests, requests.get());
        } finally { server.stop(0); }
    }
}
