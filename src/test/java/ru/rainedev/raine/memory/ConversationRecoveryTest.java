package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.llm.*;

class ConversationRecoveryTest {
    @TempDir Path dir;

    private static final class Model implements LlmClient {
        final List<String> order = new java.util.ArrayList<>();
        int notesCalls;
        int summaries;
        boolean offline;
        boolean noEmbeddings;

        @Override public String modelName() { return "test"; }
        @Override public double[] embedding(String input) {
            if (noEmbeddings) throw new UncheckedIOException(new IOException("network unavailable"));
            return new double[]{1, 0};
        }
        @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
            if (offline) throw new LlmFailure(503, "unavailable");
            String text;
            if ("notes".equals(system)) {
                notesCalls++;
                order.add(history.getFirst().content());
                if ("rejected".equals(history.getFirst().content())) throw new LlmFailure(400, "bad request");
                text = "Актуальные заметки";
            } else {
                summaries++;
                text = "Обсудили перенос встречи на утро вторника.";
            }
            var choice = new ChatResponse.Choice(0, Message.assistant(text), "stop");
            return new ChatResponse("id", "test", List.of(choice), null);
        }
    }

    private ConversationRecovery recovery(PendingConversations disk, Model llm) {
        return new ConversationRecovery(disk, new WorkingMemory(dir.resolve("notes.txt"), llm, "Test"),
                new DiaryWriter(new Diary(dir.resolve("diary")), llm, "save"), "notes", "diary");
    }

    @Test void oneRejectedConversationDoesNotBlockOthers() throws Exception {
        var disk = new PendingConversations(dir.resolve("pending"));
        var first = dir.resolve("pending/01.json");
        var second = dir.resolve("pending/02.json");
        Files.move(disk.keep(List.of(Message.user("rejected"))), first);
        Files.move(disk.keep(List.of(Message.user("good"))), second);
        var llm = new Model();
        var recovery = recovery(disk, llm);
        recovery.retryBatch();
        recovery.retryBatch();
        assertEquals(List.of(first), disk.waiting());
        assertEquals(2, llm.notesCalls);
        assertEquals(1, llm.summaries);
    }

    @Test void retriesOnlyTheUnfinishedStageWithoutScanningLiveSafetyFiles() {
        var disk = new PendingConversations(dir.resolve("pending"));
        var llm = new Model();
        var recovery = recovery(disk, llm);
        llm.noEmbeddings = true;
        assertFalse(recovery.save(List.of(Message.user("message"))));
        assertEquals(1, disk.waiting().size());
        Path inProgress = disk.keep(List.of(Message.user("another save is running")));
        llm.noEmbeddings = false;
        recovery.retryBatch();
        assertEquals(1, llm.notesCalls);
        assertEquals(2, llm.summaries);
        assertEquals(List.of(inProgress), disk.waiting());
        assertEquals(1, new Diary(dir.resolve("diary")).size());
    }

    @Test void unavailableServiceDoesNotConsumeTheWholeBacklog() {
        var disk = new PendingConversations(dir.resolve("pending"));
        disk.keep(List.of(Message.user("conversation")));
        disk.keep(List.of(Message.user("another conversation")));
        var llm = new Model();
        var recovery = recovery(disk, llm);
        llm.offline = true;
        recovery.retryBatch();
        assertEquals(2, disk.waiting().size());
        llm.offline = false;
        recovery.retryBatch();
        assertTrue(disk.waiting().isEmpty());
        assertEquals(2, llm.notesCalls);
        assertEquals(2, llm.summaries);
    }

    @Test void ifNeitherStorageNorNetworkWorksTheCallerCanRestoreTheConversation() throws Exception {
        var disk = new PendingConversations(Files.createFile(dir.resolve("not-a-directory")));
        var llm = new Model();
        llm.offline = true;
        var recovery = recovery(disk, llm);
        assertThrows(LlmFailure.class, () -> recovery.save(List.of(Message.user("unsaved"))));
    }

    @Test void restartResumesAtDiaryWithoutOverwritingNewerNotes() throws Exception {
        var disk = new PendingConversations(dir.resolve("pending"));
        var model = new Model();
        model.noEmbeddings = true;
        assertFalse(recovery(disk, model).save(List.of(Message.user("yesterday"))));
        assertEquals(1, disk.waiting().size());
        Path notes = dir.resolve("notes.txt");
        Files.writeString(notes, "сегодня встречу отменили");
        model.noEmbeddings = false;
        recovery(disk, model).retryBatch();
        assertEquals(1, model.notesCalls);
        assertEquals("сегодня встречу отменили", Files.readString(notes));
        assertEquals(1, new Diary(dir.resolve("diary")).size());
        assertTrue(disk.waiting().isEmpty());
    }

    @Test void outagesAndConcurrentLiveSavesCannotReverseTheNotesTimeline() throws Exception {
        var disk = new PendingConversations(dir.resolve("pending"));
        Files.move(disk.keep(List.of(Message.user("встреча в пять"))), dir.resolve("pending/01.json"));
        Files.move(disk.keep(List.of(Message.user("перенесли на семь"))), dir.resolve("pending/02.json"));
        var model = new Model();
        var recovery = recovery(disk, model);
        model.offline = true;
        recovery.retryBatch();
        model.offline = false;
        assertFalse(recovery.save(List.of(Message.user("отменили"))));
        assertEquals(3, disk.waiting().size());
        recovery.retryBatch();
        assertEquals(List.of("встреча в пять", "перенесли на семь", "отменили"), model.order);
        assertTrue(disk.waiting().isEmpty());
    }
}
