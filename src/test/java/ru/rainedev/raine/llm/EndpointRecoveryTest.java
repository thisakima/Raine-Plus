package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

class EndpointRecoveryTest {
    private record Reply(int statusCode, String body, HttpRequest request) implements HttpResponse<String> {
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private static OpenAiCompatibleClient client(OpenAiCompatibleClient.Sender sender) {
        return new OpenAiCompatibleClient(new Config.Llm("http://test.invalid", "chat", "one,two", 0),
                new Config.Embedding("http://test.invalid/", "one,two", "embedding"), sender,
                delay -> fail("Unexpected retry delay " + delay));
    }

    @Test void exhaustedQuotaImmediatelySwitchesKeyAndSharesCooldownWithEmbeddings() {
        for (int status : List.of(429, 200)) {
            var keys = new ArrayList<String>();
            var client = client(request -> {
                String auth = request.headers().firstValue("Authorization").orElseThrow();
                keys.add(auth);
                if (auth.equals("Bearer one")) {
                    return new Reply(status, """
                            {"error":{"status":429,"code":"insufficient_quota"}}
                            """, request);
                }
                return new Reply(200, """
                        {"choices":[{"message":{"role":"assistant","content":"ok"}}],"data":[{"embedding":[1,2]}]}
                        """, request);
            });
            assertEquals("ok", client.chat("sys", List.of(), null).text());
            assertArrayEquals(new double[]{1, 2}, client.embedding("text"));
            assertEquals(List.of("Bearer one", "Bearer two", "Bearer two"), keys);
        }
    }

    @Test void embeddedNumericStatusAndInvalidKeyAreNotRetriedOnTheSameAccount() {
        for (String code : List.of("401", "\"invalid_api_key\"")) {
            var keys = new ArrayList<String>();
            var client = client(request -> {
                keys.add(request.headers().firstValue("Authorization").orElseThrow());
                return new Reply(200, keys.size() == 1 ? "{\"error\":{\"code\":" + code + "}}"
                        : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}", request);
            });
            assertEquals("ok", client.chat("sys", List.of(), null).text());
            assertEquals(List.of("Bearer one", "Bearer two"), keys);
        }
    }

    @Test void zeroEmbeddingDoesNotPoisonTheCache() {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var client = client(request -> new Reply(200, "{\"data\":[{\"embedding\":[0,"
                + count.getAndIncrement() + "]}]}", request));
        assertThrows(IllegalStateException.class, () -> client.embedding("text"));
        assertArrayEquals(new double[]{0, 1}, client.embedding("text"));
    }

    @Test void toolBatchMustBeUnambiguousBeforeAnyActionsCanRun() {
        String call = """
                {"id":"a","type":"function","function":{"name":"send","arguments":"{}"}}
                """.strip();
        for (String invalid : List.of(call + "," + call, call.replace("\"a\"", "\"\""),
                call.replace("\"send\"", "null"), call + ",null")) {
            var client = client(request -> new Reply(200, """
                    {"choices":[{"message":{"role":"assistant","tool_calls":[%s]}}]}
                    """.formatted(invalid), request));
            assertThrows(LlmFailure.class, () -> client.chat("sys", List.of(), null), invalid);
        }
    }

    @Test void cutOffBatchIsDiscardedBeforeProtocolValidation() {
        var client = client(request -> new Reply(200, """
                {"choices":[{"finish_reason":"length","message":{"role":"assistant",
                "tool_calls":[{"id":"a","function":{"name":"send"}},{"id":"b"}]}}],
                "usage":{"total_tokens":123}}
                """, request));
        var answer = client.chat("sys", List.of(), null);
        assertTrue(answer.truncated());
        assertTrue(answer.toolCalls().isEmpty());
        assertEquals(123, answer.totalTokens());
    }
}
