package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

class SleepConsolidationTest {

    private static final class ScriptedLlm implements LlmClient {
    @Override public String modelName() { return "test-model"; }
        private final Deque<String> answers = new ArrayDeque<>();
        int chatCalls;

        ScriptedLlm willAnswer(String text) {
            answers.addLast(text);
            return this;
        }

        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
            chatCalls++;
            String text = answers.isEmpty() ? "" : answers.removeFirst();
            Message message = new Message(Message.Role.ASSISTANT, text, List.of(), null, null);
            return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0, message, "stop")),
                    ChatResponse.Usage.EMPTY);
        }

        @Override
        public double[] embedding(String input) {
            return new double[] {1, 0, 0};
        }
    }

    private SleepConsolidation consolidation(Diary diary, ScriptedLlm llm, Path archive) {
        return new SleepConsolidation(diary, llm, "перепиши", archive, 4000, new Random(1));
    }

    @Test
    void mergedEntriesReplaceTheOldOnes(@TempDir Path dir) {
        Diary diary = new Diary(dir);
        diary.save("Ездили на Байкал в июле, было холодно", new double[] {1, 0, 0});
        diary.save("Байкал запомнился прозрачной водой", new double[] {1, 0, 0});

        ScriptedLlm llm = new ScriptedLlm()
                .willAnswer("{\"confidence\":0.5}\nПоездка на Байкал в июле: холодно, вода прозрачная.");

        consolidation(diary, llm, dir.resolve("archive")).run(Duration.ofMinutes(5), () -> false);

        Diary after = new Diary(dir);
        assertEquals(1, after.size(), "две близкие записи должны стать одной");
        assertTrue(after.query(new double[] {1, 0, 0}).getFirst().entry().body().contains("прозрачная"));
    }

    @Test
    void oldEntriesGoToArchiveNotToOblivion(@TempDir Path dir) throws IOException {
        // алгоритм переписывает память необратимо — возможность вернуться дороже места
        Diary diary = new Diary(dir);
        diary.save("Что-то, что перепишут", new double[] {1, 0, 0});

        Path archive = dir.resolve("archive");
        consolidation(diary, new ScriptedLlm().willAnswer("{\"confidence\":0.5}\nПереписанная запись."), archive)
                .run(Duration.ofMinutes(5), () -> false);

        assertTrue(Files.isDirectory(archive), "архив должен появиться");
        try (var files = Files.list(archive)) {
            var archived = files.toList();
            assertEquals(1, archived.size(), "прежняя запись обязана сохраниться в архиве");
            // Проверяем не только факт файла: пустой/битый архив проходил
            // счётчик, хотя исходная память уже потеряна.
            assertTrue(Files.readString(archived.getFirst()).contains("Что-то, что перепишут"),
                    "в архиве должен лежать исходный текст");
        }
    }

    @Test
    void establishedFactsAreNeverRewritten(@TempDir Path dir) throws IOException {
        Diary diary = new Diary(dir);
        diary.save("Установленный факт", new double[] {1, 0, 0});
        // помечаем как факт вручную: такие записи алгоритм трогать не должен
        Path file;
        try (var files = Files.list(dir)) {
            file = files.filter(p -> p.toString().endsWith(".md")).findFirst().orElseThrow();
        }
        Files.writeString(file, Files.readString(file).replace("\"confidence\":0.0", "\"confidence\":1.0"));

        consolidation(new Diary(dir), new ScriptedLlm().willAnswer("{\"confidence\":0.5}\nПопытка переписать факт."),
                dir.resolve("archive")).run(Duration.ofMinutes(5), () -> false);

        assertTrue(Files.exists(file), "факт должен остаться на месте");
    }

    @Test
    void forgottenEntriesAreNotStored(@TempDir Path dir) {
        Diary diary = new Diary(dir);
        diary.save("Незначительная мелочь", new double[] {1, 0, 0});

        consolidation(diary, new ScriptedLlm().willAnswer("{\"confidence\":-1.0}\nэто стоит забыть"),
                dir.resolve("archive")).run(Duration.ofMinutes(5), () -> false);

        assertEquals(0, new Diary(dir).size(), "помеченное к забвению не сохраняется");
    }

    @Test
    void diaryIsGoneOverAgainWhileTheNightLasts(@TempDir Path dir) {
        // за долгую ночь память пересматривается глубже одного прохода,
        // но круг, не изменивший ничего, — последний: остаток ночи проходит спокойно
        Diary diary = new Diary(dir);
        for (int i = 0; i < 4; i++) {
            diary.save("Запись номер " + i + " про поездку и разговоры", new double[] {1, 0, 0});
        }

        ScriptedLlm llm = new ScriptedLlm()
                .willAnswer("{\"confidence\":0.5}\nСведено, заход первый.")
                .willAnswer("{\"confidence\":0.5}\nСведено, заход второй.")
                .willAnswer("{\"confidence\":0.5}\nСведено, заход третий.");

        // короткий предел объёма: записи сводятся по нескольку, а не все разом
        new SleepConsolidation(diary, llm, "перепиши", dir.resolve("archive"), 20, new Random(1))
                .run(Duration.ofMinutes(5), () -> false);

        assertTrue(llm.chatCalls >= 2, "после первого прохода работа продолжается: " + llm.chatCalls);
        assertTrue(llm.chatCalls < 20, "и всё же останавливается, а не крутится всю ночь: " + llm.chatCalls);
    }

    @Test
    void wakingUpStopsTheWork(@TempDir Path dir) {
        Diary diary = new Diary(dir);
        for (int i = 0; i < 5; i++) {
            diary.save("Запись номер " + i, new double[] {i, 1, 0});
        }
        ScriptedLlm llm = new ScriptedLlm();

        consolidation(diary, llm, dir.resolve("archive")).run(Duration.ofMinutes(5), () -> true);

        assertEquals(0, llm.chatCalls, "если её позвали, память не пересматривается");
    }

    @Test
    void garbageFromModelIsNotStored(@TempDir Path dir) {
        Diary diary = new Diary(dir);
        diary.save("Настоящая запись", new double[] {1, 0, 0});

        consolidation(diary, new ScriptedLlm()
                        .willAnswer("<｜｜DSML｜｜tool_calls>")
                        .willAnswer("<｜｜DSML｜｜tool_calls>")
                        .willAnswer("<｜｜DSML｜｜tool_calls>"),
                dir.resolve("archive")).run(Duration.ofMinutes(5), () -> false);

        Diary after = new Diary(dir);
        assertEquals(1, after.size(), "прежняя запись остаётся на месте");
        assertFalse(after.query(new double[] {1, 0, 0}).getFirst().entry().body().contains("DSML"));
    }

    @Test
    void emptyDiaryIsNotAProblem(@TempDir Path dir) {
        ScriptedLlm llm = new ScriptedLlm();

        consolidation(new Diary(dir), llm, dir.resolve("archive")).run(Duration.ofMinutes(5), () -> false);

        assertEquals(0, llm.chatCalls);
    }

    /**
     * Токены эмбеддингов входят в ночной лимит: drainEmbeddingTokens после
     * каждого вызова вектора. Запросов хватает с избытком, токенов — одна
     * штука: chat её не тратит, лимит исчерпывают только токены первого
     * эмбеддинга. Без дренажа tokens оставался бы нулём, и второй эмбеддинг
     * начинался бы.
     */
    @Test
    void embeddingTokensDrainIntoNightBudget(@TempDir Path dir) {
        Diary diary = new Diary(dir);
        diary.save("Ездили на Байкал в июле, было холодно", new double[] {1, 0, 0});

        java.util.concurrent.atomic.AtomicInteger embeddingCalls =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicLong pendingTokens =
                new java.util.concurrent.atomic.AtomicLong();
        LlmClient llm = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public ChatResponse chat(String s, List<Message> h, JsonNode t) {
                // ответ из двух записей: вектор считается для каждой
                Message m = new Message(Message.Role.ASSISTANT,
                        "{\"confidence\":0.5}\nСведено про Байкал.\n---\n{\"confidence\":0.5}\nСведено про холод.",
                        List.of(), null, null);
                return new ChatResponse("id", "test",
                        List.of(new ChatResponse.Choice(0, m, "stop")), ChatResponse.Usage.EMPTY);
            }
            @Override public double[] embedding(String input) {
                embeddingCalls.incrementAndGet();
                pendingTokens.addAndGet(50_000);
                return new double[] {1, 0, 0};
            }
            @Override public long drainEmbeddingTokens() {
                return pendingTokens.getAndSet(0);
            }
        };

        new SleepConsolidation(diary, llm, () -> "перепиши", dir.resolve("archive"), 4000,
                new Random(1), 20, 1)
                .run(Duration.ofMinutes(5), () -> false);

        assertEquals(1, embeddingCalls.get(),
                "токены первого эмбеддинга должны исчерпать ночной лимит — второй не начинается");
        assertEquals(1, new Diary(dir).size(), "пересмотр не завершён — исходная запись на месте");
    }

    @Test
    void headerWithWordConfidenceIsStillAHeader(@TempDir Path dir) {
        // модель написала уверенность словом: заголовок всё равно заголовок,
        // иначе его строка оставалась бы первой строкой воспоминания навсегда
        Diary diary = new Diary(dir);
        diary.save("Ездили на Байкал в июле, было холодно", new double[] {1, 0, 0});

        consolidation(diary, new ScriptedLlm()
                        .willAnswer("{\"confidence\":\"high\"}\nПоездка на Байкал: холодно, вода прозрачная."),
                dir.resolve("archive")).run(Duration.ofMinutes(5), () -> false);

        Diary after = new Diary(dir);
        assertEquals(1, after.size());
        DiaryEntry entry = after.query(new double[] {1, 0, 0}).getFirst().entry();
        assertEquals("Поездка на Байкал: холодно, вода прозрачная.", entry.body());
        assertEquals(0, entry.metadata().confidence(), 1e-9, "нечисловая уверенность — неизвестная, а не сбой");
    }

    @Test
    void recordStartingWithBraceIsTextNotABrokenHeader(@TempDir Path dir) {
        // JSON-цитата или код в начале записи: распарсить заголовок не вышло —
        // значит, это текст, и обрывать из-за него заход нельзя
        Diary diary = new Diary(dir);
        diary.save("Ездили на Байкал в июле, было холодно", new double[] {1, 0, 0});

        consolidation(diary, new ScriptedLlm().willAnswer("{broken}\nЦитата с фигурной скобкой в начале."),
                dir.resolve("archive")).run(Duration.ofMinutes(5), () -> false);

        DiaryEntry entry = new Diary(dir).query(new double[] {1, 0, 0}).getFirst().entry();
        assertEquals("{broken}\nЦитата с фигурной скобкой в начале.", entry.body());
    }
}
