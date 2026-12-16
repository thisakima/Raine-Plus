package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TranscriptStorageTest {
    @Test void bothHalvesArePrivateAndShareOneName(@TempDir Path dir) throws Exception {
        var request = new ObjectMapper().createObjectNode().put("text", "private");
        Transcript.savePair(dir, request, "reply");
        try (var files = Files.list(dir)) {
            var pair = files.sorted().toList();
            assertEquals(2, pair.size());
            assertEquals(pair.getFirst().getFileName().toString().replace(".0request.", ".1response."),
                    pair.getLast().getFileName().toString());
            assertEquals(request.toPrettyString(), Files.readString(pair.getFirst()));
            assertEquals("reply", Files.readString(pair.getLast()));
            if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                for (Path file : pair) {
                    assertTrue(PosixFilePermissions.fromString("rw-------").containsAll(Files.getPosixFilePermissions(file)));
                }
            }
        }
    }

    @Test void trimmingDoesNotDeleteOtherFilesWithSimilarSuffixes(@TempDir Path dir) throws Exception {
        var unrelated = Files.writeString(dir.resolve("notes.1response.json"), "keep");
        var old = Files.writeString(dir.resolve("20250101-010203-001-1234abcd.1response.json"), "old");
        var link = Files.createSymbolicLink(dir.resolve("20250101-010203-002-1234abcd.1response.json"), unrelated);
        Transcript.savePair(dir, new ObjectMapper().createObjectNode(), "ok");
        assertFalse(Files.exists(old));
        assertTrue(Files.isSymbolicLink(link));
        assertEquals("keep", Files.readString(unrelated));
    }
}
