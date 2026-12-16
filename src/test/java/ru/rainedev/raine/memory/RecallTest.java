package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

class RecallTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Изображает подагента: сначала ищет, потом отвечает. */
    private static final class ScriptedLlm implements LlmClient {
    @Override public String modelName() { return "test-model"; }
        private final Deque<ChatResponse> answers = new ArrayDeque<>();
        private ChatResponse repeating;
        int chatCalls;

        ScriptedLlm searches(String cue) {
            answers.addLast(response("", List.of(new ToolCall("c" + answers.size(), "function",
                    new ToolCall.Function("query", "{\"text\":\"" + cue + "\"}")))));
            return this;
        }

        /** История, которую подагент видел на каждом обращении к модели. */
        final List<List<Message>> seen = new java.util.ArrayList<>();

        List<String> searchResultsSeenOn(int call) {
            return seen.get(call).stream()
                    .filter(message -> message.role() == Message.Role.TOOL)
                    .map(Message::content).toList();
        }

        ScriptedLlm says(String text) {
            answers.addLast(response(text, List.of()));
            return this;
        }

        ScriptedLlm alwaysSearches() {
            repeating = response("", List.of(new ToolCall("c", "function",
                    new ToolCall.Function("query", "{\"text\":\"поездка\"}"))));
            return this;
        }

        ScriptedLlm alwaysSaysWithoutSearching() {
            repeating = response("просто отвечаю без поиска", List.of());
            return this;
        }

        private static ChatResponse response(String text, List<ToolCall> calls) {
            Message message = new Message(Message.Role.ASSISTANT, text, calls, null, null);
            return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, message, "stop")),
                    ChatResponse.Usage.EMPTY);
        }

        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            chatCalls++;
            seen.add(List.copyOf(history));
            if (!answers.isEmpty()) {
                return answers.removeFirst();
            }
            return repeating != null ? repeating : response("нечего добавить", List.of());
        }

        @Override
        public double[] embedding(String input) {
            return new double[] {1, 0, 0};
        }
    }

    private static Diary diaryWith(Path dir, String... bodies) {
        Diary diary = new Diary(dir);
        for (String body : bodies) {
            diary.save(body, new double[] {1, 0, 0});
        }
        return diary;
    }

    private static String call(Tool tool, String query) {
        try {
            return tool.call(MAPPER.readTree("{\"query\":\"" + query + "\"}"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void searchesDiaryAndReturnsSummary(@TempDir Path dir) {
        Diary diary = diaryWith(dir, "Серёжа ездил на Байкал в июле");
        ScriptedLlm llm = new ScriptedLlm().searches("Байкал").says("Он ездил на Байкал в июле.");

        String answer = call(new Recall(diary, llm, "характер").asTool(() -> ""), "что я знаю про поездки Серёжи?");

        assertEquals("Он ездил на Байкал в июле.", answer);
    }

    @Test
    void asksForMoreContextOnShortQuery(@TempDir Path dir) {
        ScriptedLlm llm = new ScriptedLlm();

        String answer = call(new Recall(diaryWith(dir, "что-то"), llm, "характер").asTool(() -> ""), "кто");

        assertTrue(answer.contains("too short query"), answer);
        assertEquals(0, llm.chatCalls, "короткий запрос отсекается до обращения к модели");
    }

    @Test
    void insistsOnSearchingBeforeAnswering(@TempDir Path dir) {
        // подагент обязан заглянуть в память, а не сочинять из головы
        ScriptedLlm llm = new ScriptedLlm().says("и так всё знаю").searches("Байкал").says("Ездил на Байкал.");

        String answer = call(new Recall(diaryWith(dir, "поездка на Байкал"), llm, "характер").asTool(() -> ""),
                "что я знаю про поездки?");

        assertEquals("Ездил на Байкал.", answer);
        assertEquals(3, llm.chatCalls);
    }

    @Test
    @Timeout(20)
    void stopsWhenSubagentKeepsSearchingForever(@TempDir Path dir) {
        // в оригинале цикл не ограничен и способен крутиться бесконечно
        ScriptedLlm llm = new ScriptedLlm().alwaysSearches();

        String result = call(new Recall(diaryWith(dir, "поездка на Байкал"), llm, "характер")
                .asTool(() -> ""), "расскажи всё");
        assertTrue(result.contains("поездка на Байкал"), result);

        assertTrue(llm.chatCalls <= 8, "подагент должен останавливаться, было вызовов: " + llm.chatCalls);
    }

    @Test
    void stopsWhenSubagentNeverSearches(@TempDir Path dir) {
        ScriptedLlm llm = new ScriptedLlm().alwaysSaysWithoutSearching();

        String answer = call(new Recall(diaryWith(dir, "поездка"), llm, "характер").asTool(() -> ""), "расскажи всё");

        assertTrue(llm.chatCalls <= 8, "было вызовов: " + llm.chatCalls);
        assertEquals("Ничего не нашлось.", answer);
    }

    @Test
    void tellsSubagentWhenEverythingWasAlreadyGiven(@TempDir Path dir) {
        // подсказка, до которой в оригинале управление не доходило
        ScriptedLlm llm = new ScriptedLlm().searches("Байкал").searches("Байкал").says("готово");

        call(new Recall(diaryWith(dir, "поездка на Байкал"), llm, "характер").asTool(() -> ""), "что я знаю?");

        assertEquals(3, llm.chatCalls);
        // второй поиск обязан сообщить, что всё уже выдано, а не «ничего не найдено»
        List<String> results = llm.searchResultsSeenOn(2);
        assertEquals(2, results.size(), "оба поиска должны быть в истории: " + results);
        assertTrue(results.get(0).contains("поездка на Байкал"), results.get(0));
        assertTrue(results.get(1).contains("skipped as duplicates"), results.get(1));
        assertFalse(results.get(1).contains("No relevant memories"), results.get(1));
    }

    @Test
    void memoryRequestOnlyAsksForTheMissingDetail(@TempDir Path dir) {
        ScriptedLlm llm = new ScriptedLlm().searches("встреча").says("у входа");
        Tool tool = new Recall(diaryWith(dir, "встреча у входа"), llm, "характер")
                .asTool(() -> "Серёжа спрашивает про встречу");
        assertEquals("у входа", call(tool, "где мы встречаемся?"));
        String request = llm.seen.getFirst().getFirst().content();
        assertTrue(request.contains("Серёжа спрашивает про встречу"));
        assertTrue(request.contains("где мы встречаемся?"));
        assertFalse(request.contains("improve my reaction"));
        assertFalse(tool.asJson().toString().contains("USE THIS PROACTIVELY"));
    }

    @Test
    void emptyDiaryAnswersHonestly(@TempDir Path dir) {
        ScriptedLlm llm = new ScriptedLlm().says("выдуманное воспоминание");

        String answer = call(new Recall(new Diary(dir), llm, "характер").asTool(() -> ""), "что я знаю про это?");

        assertEquals("Ничего не нашлось.", answer);
        assertEquals(0, llm.chatCalls);
    }

    @Test
    void usedEntryGainsExperienceButStaysSearchable(@TempDir Path dir) {
        Diary diary = diaryWith(dir, "поездка на Байкал");
        ScriptedLlm llm = new ScriptedLlm().searches("Байкал").says("готово");

        call(new Recall(diary, llm, "характер").asTool(() -> ""), "что я знаю про поездки?");

        Diary.Match match = diary.query(new double[] {1, 0, 0}).getFirst();
        assertEquals(1, match.entry().metadata().usageCount());
        assertTrue(match.entry().metadata().score() > 0);
    }
}
