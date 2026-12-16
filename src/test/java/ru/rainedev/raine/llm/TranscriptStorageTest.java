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
}
