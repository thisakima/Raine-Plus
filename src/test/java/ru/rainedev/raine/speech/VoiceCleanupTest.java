package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VoiceCleanupTest {
    @Test
    void pruneOnlyGeneratedVoiceFiles(@TempDir Path dir) throws Exception {
        var personal = Files.createFile(dir.resolve("2026-concert.ogg"));
        var old = Files.createFile(dir.resolve("1600000000000.ogg"));
        var oldWithSuffix = Files.createFile(dir.resolve("1600000000000-abcd9821.ogg"));
        var fresh = Files.createFile(dir.resolve(System.currentTimeMillis() + "-aaaaffff.ogg"));
        new VoiceGenerator(null, dir).prune();
        assertTrue(Files.exists(personal));
        assertTrue(Files.exists(fresh));
        assertTrue(Files.notExists(old));
        assertTrue(Files.notExists(oldWithSuffix));
    }
}
