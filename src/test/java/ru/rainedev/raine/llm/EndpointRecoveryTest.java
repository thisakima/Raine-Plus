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

    @Test void missingProtocolDefaultsAreRestoredBeforeReusingTheReply() {
        var client = client(request -> new Reply(200, """
                {"choices":[{"message":{"tool_calls":[{"id":"a","function":{"name":"wait"}}]}}]}
                """, request));
        var answer = client.chat("sys", List.of(), null).firstMessage().orElseThrow();
        assertEquals(Message.Role.ASSISTANT, answer.role());
        assertEquals("function", answer.toolCallsOrEmpty().getFirst().type());
        var tools = new com.fasterxml.jackson.databind.ObjectMapper().createArrayNode().add("wait");
        var history = List.of(answer, Message.toolResult("a", "ok"));
        assertEquals("assistant", client.chatBody("sys", history, tools).path("messages").path(1).path("role").asText());
    }

    @Test void aWrongMessageRoleCannotExecuteTools() {
        for (String role : List.of("system", "user", "tool")) {
            var client = client(request -> new Reply(200, """
                    {"choices":[{"message":{"role":"%s","tool_calls":[{"id":"a","function":{"name":"wait"}}]}}]}
                    """.formatted(role), request));
            assertThrows(LlmFailure.class, () -> client.chat("sys", List.of(), null));
        }
    }

    @Test void cutOffImageDescriptionDoesNotBecomeARealCaption() {
        for (String reason : List.of("length", "content_filter")) {
            var client = client(request -> new Reply(200, """
                    {"choices":[{"finish_reason":"%s","message":{"role":"assistant","content":"На фото виден"}}]}
                    """.formatted(reason), request));
            assertEquals("", client.describeImage("test", "sys", "", new byte[32]));
        }
    }

    @Test void errorInsideAChoiceCannotTriggerAPartialAction() {
        for (String code : List.of("invalid_api_key", "insufficient_quota")) {
            var keys = new ArrayList<String>();
            var client = client(request -> {
                keys.add(request.headers().firstValue("Authorization").orElseThrow());
                String body = keys.size() == 1 ? """
                        {"choices":[{"error":{"type":"%s"},"message":{"tool_calls":[
                          {"id":"a","function":{"name":"send"}}]}}]}
                        """.formatted(code) : """
                        {"choices":[{"message":{"content":"OK"}}]}
                        """;
                return new Reply(200, body, request);
            });
            var answer = client.chat("sys", List.of(), null);
            assertEquals("OK", answer.text());
            assertTrue(answer.toolCalls().isEmpty());
            assertEquals(List.of("Bearer one", "Bearer two"), keys);
        }
    }

    @Test void failedOrRefusedCompletionsDiscardEvenSyntacticallyValidCalls() {
        for (String reason : List.of("error", " CANCELED ", "incomplete", "safety", "max_output_tokens", "stop")) {
            var client = client(request -> new Reply(200, """
                    {"choices":[{"finish_reason":"%s","message":{"refusal":%s,"tool_calls":[
                      {"id":"a","function":{"name":"send"}}]}}]}
                    """.formatted(reason, reason.equals("stop") ? "\"refused\"" : "null"), request));
            var answer = client.chat("sys", List.of(), null);
            assertTrue(answer.truncated(), reason);
            assertTrue(answer.toolCalls().isEmpty());
        }
    }

    @Test void accountErrorMentioningTokensCannotFlushConversationMemory() {
        var failure = new LlmFailure(402, "insufficient credits for maximum context length");
        assertTrue(failure.requiresOperator());
        assertFalse(failure.contextOverflow());
    }

    @Test void visionCannotSaveAnEchoedUserMessageAsTheCaption() {
        var client = client(request -> new Reply(200, """
                {"choices":[{"message":{"role":"user","content":"describe this"}}]}
                """, request));
        assertThrows(LlmFailure.class, () -> client.describeImage("test", "sys", "", new byte[32]));
    }
}
