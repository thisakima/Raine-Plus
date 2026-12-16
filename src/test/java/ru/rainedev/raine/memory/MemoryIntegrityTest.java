package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.llm.*;

class MemoryIntegrityTest {
    @TempDir Path dir;

    private record Model(String text) implements LlmClient {
        @Override public String modelName() { return "test"; }
        @Override public double[] embedding(String input) { return new double[]{1, 0}; }
        @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
            var choice = new ChatResponse.Choice(0, Message.assistant(text), "stop");
            return new ChatResponse("id", "test", List.of(choice), null);
        }
    }

    @Test void refusalsCannotReplaceMemoryOrCauseOriginalsToBeArchived() throws IOException {
        var llm = new Model("I'm sorry, I can't assist with that request.");
        Path notes = dir.resolve("notes.txt");
        Files.writeString(notes, "important");
        var history = List.of(Message.user("привет"));
        assertFalse(new WorkingMemory(notes, llm, "Test").update("sys", history));
        assertEquals("important", Files.readString(notes));
        var diary = new Diary(dir);
        var original = diary.save("Обещание на завтра", new double[]{1, 0});
        assertThrows(IllegalStateException.class, () -> new DiaryWriter(diary, llm, "save").saveStrict("sys", history));
        new SleepConsolidation(diary, llm, "rewrite", dir.resolve("archive"), 4000, new Random(1))
                .run(Duration.ofSeconds(2), () -> false);
        assertEquals(original.body(), diary.queryAll(new double[]{1, 0}).getFirst().entry().body());
        assertTrue(Files.exists(dir.resolve(original.id() + ".md")));
    }

    @Test void unreadableNotesAreNotTreatedAsAnEmptyMemory() throws IOException {
        Path notes = dir.resolve("notes.txt");
        byte[] damaged = {(byte) 0xc3, (byte) 0xff};
        Files.write(notes, damaged);
        var memory = new WorkingMemory(notes, new Model("new notes"), "Test");
        assertFalse(memory.update("sys", List.of(Message.user("text"))));
        assertArrayEquals(damaged, Files.readAllBytes(notes));
    }

    @Test void archiveNameCollisionKeepsBothOriginals() throws IOException {
        var diary = new Diary(dir);
        var existing = diary.save("Вторая версия воспоминания", new double[]{1, 0});
        Path archive = Files.createDirectory(dir.resolve("archive"));
        Path previous = archive.resolve(existing.id() + ".md");
        Files.writeString(previous, "Первая версия");
        new SleepConsolidation(diary, new Model("Новое воспоминание после сна"), "rewrite", archive, 4000, new Random(1))
                .run(Duration.ofSeconds(2), () -> false);
        assertEquals("Первая версия", Files.readString(previous));
        try (var files = Files.list(archive)) {
            var paths = files.toList();
            assertEquals(2, paths.size());
            assertTrue(Files.readString(paths.stream().filter(p -> !p.equals(previous)).findFirst().orElseThrow())
                    .contains(existing.body()));
        }
    }

    @Test void aMissingOriginalRollsBackTheWholeGroupWithoutRestoringANamesake() throws IOException {
        var diary = new Diary(dir);
        var first = diary.save("Первая запись до сна", new double[]{1, 0});
        var second = diary.save("Вторая запись до сна", new double[]{1, 0});
        Path archive = Files.createDirectory(dir.resolve("archive"));
        Files.writeString(archive.resolve(first.id() + ".md"), "архивная копия");
        var sleep = new SleepConsolidation(diary, new Model("Новое воспоминание после сна"), () -> {
            try { Files.deleteIfExists(dir.resolve(first.id() + ".md")); }
            catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            return "rewrite";
        }, archive, 4000, new Random(1));
        sleep.run(Duration.ofSeconds(2), () -> false);
        assertEquals(1, diary.size());
        assertEquals(second.body(), diary.queryAll(new double[]{1, 0}).getFirst().entry().body());
        assertEquals("архивная копия", Files.readString(archive.resolve(first.id() + ".md")));
    }

    @Test void validPagesStillFillLimitWhenNewerDatesAreInvalid(@TempDir Path journalDir) throws IOException {
        var journal = new Journal(journalDir);
        Files.writeString(journalDir.resolve("2026-02-31.md"), "broken");
        Files.writeString(journalDir.resolve("2026-02-28.md"), "good");
        assertEquals("good", journal.recent(1).getFirst().text());
        assertTrue(journal.recent(-1).isEmpty());
    }

    @Test void smallVectorsSurviveSaveAndReload() {
        var diary = new Diary(dir);
        double[] input = {1e-10, 2e-10};
        diary.save("не терять", input);
        diary.reload();
        assertEquals(1, diary.query(input).getFirst().relatedness(), 1e-12);
    }

    @Test void cosineIsScaleIndependentEvenForExtremeFiniteValues() {
        for (double scale : List.of(1e-280, 1e280)) {
            assertEquals(1, Similarity.cosine(new double[]{scale, -scale}, new double[]{1, -1}), 1e-12);
            assertEquals(.5, Similarity.cosine(new double[]{scale, scale}, new double[]{1, -1}), 1e-12);
        }
    }

    @Test void onlyAnExplicitMinusOneMayForgetMemories() throws Exception {
        for (String invalid : List.of("-2", "-0.995", "0.5,\"confidence\":-1", "-1,\"extra\":1")) {
            var diary = new Diary(Files.createTempDirectory(dir, "memory"));
            var original = diary.save("Обещание, которое нельзя терять", new double[]{1, 0});
            var model = new Model("{\"confidence\":" + invalid + "}\nОшибочная замена записи.");
            new SleepConsolidation(diary, model, "rewrite", diary.directory().resolve("archive"), 4000, new Random(1))
                    .run(Duration.ofSeconds(2), () -> false);
            assertTrue(Files.exists(diary.directory().resolve(original.id() + ".md")), invalid);
            assertEquals(1, diary.size());
        }
    }

    @Test void editingAMemoryWhileTheModelIsThinkingPreservesTheNewVersion() {
        var diary = new Diary(dir);
        var original = diary.save("Старая версия записи", new double[]{1, 0});
        var file = dir.resolve(original.id() + ".md");
        var sleep = new SleepConsolidation(diary, new Model("Пересказ старой версии записи"), () -> {
            try {
                Files.writeString(file, Files.readString(file).replace("Старая версия", "Новая версия"));
            } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            return "rewrite";
        }, dir.resolve("archive"), 4000, new Random(1));
        sleep.run(Duration.ofSeconds(2), () -> false);
        assertEquals(1, diary.size());
        assertEquals("Новая версия записи", diary.queryAll(new double[]{1, 0}).getFirst().entry().body());
    }

    @Test void daytimeEmbeddingsDoNotReduceTheNextNightBudget() {
        var diary = new Diary(dir);
        diary.save("Старая версия записи", new double[]{1, 0});
        var model = new LlmClient() {
            long spent = 100_000;
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { return new double[]{1, 0}; }
            @Override public long drainEmbeddingTokens() { long n = spent; spent = 0; return n; }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                return new Model("Новая версия записи").chat(system, history, tools);
            }
        };
        new SleepConsolidation(diary, model, "rewrite", dir.resolve("archive"), 4000, new Random(1))
                .run(Duration.ofSeconds(2), () -> false);
        assertEquals("Новая версия записи", diary.queryAll(new double[]{1, 0}).getFirst().entry().body());
    }

    @Test void plainTextToolMarkupCannotReplaceWorkingMemory() throws IOException {
        var file = dir.resolve("notes");
        Files.writeString(file, "помню");
        for (var text : List.of("<tool_call>example</tool_call>", "<INVOKE name=\"example\">", "<｜tool▁calls▁begin｜>")) {
            var memory = new WorkingMemory(file, new Model(text), "Test");
            assertFalse(memory.update("sys", List.of(Message.user("test"))), text);
            assertEquals("помню", Files.readString(file));
        }
    }
}
