package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaSelectionTest {
    @Test void selectedFileMustStillBeARegularLibraryFile(@TempDir Path dir) throws Exception {
        Path actual = Files.createFile(dir.resolve("image.jpg"));
        Path alias = Files.createSymbolicLink(dir.resolve("alias.jpg"), actual);
        Files.createDirectory(dir.resolve("album.jpg"));
        assertEquals(actual, TelegramTools.mediaFile(dir, "image.jpg"));
        assertNull(TelegramTools.mediaFile(dir, alias.getFileName().toString()));
        assertNull(TelegramTools.mediaFile(dir, "album.jpg"));
        assertNull(TelegramTools.mediaFile(dir, null));
        assertNull(TelegramTools.mediaFile(null, "image.jpg"));
        assertTrue(TelegramTools.mediaNames(null, 10).isEmpty());
    }

    @Test void partialIndexDoesNotRemoveUnlistedMediaOrReturnLinks(@TempDir Path dir) throws Exception {
        var actual = Files.createFile(dir.resolve("image.jpg"));
        var preserved = Files.createFile(dir.resolve("lost.jpg"));
        Files.createSymbolicLink(dir.resolve("alias.jpg"), actual);
        Files.writeString(dir.resolve("index.txt"), "image.jpg\timage\nalias.jpg\talias\nlost.jpg");
        var library = new MemeLibrary(dir, null, p -> "");
        assertEquals(actual, library.resolve("image.jpg"));
        assertNull(library.resolve("alias.jpg"));
        assertTrue(Files.exists(preserved));
        assertNull(library.resolve(actual.toString()));
    }
}
