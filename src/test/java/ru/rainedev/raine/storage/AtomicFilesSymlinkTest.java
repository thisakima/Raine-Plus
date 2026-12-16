package ru.rainedev.raine.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Запись через симлинк должна обновлять настоящий файл, а не подменять ссылку. */
class AtomicFilesSymlinkTest {

    @Test
    void writesThroughSymlinkInsteadOfReplacingIt(@TempDir Path dir) throws Exception {
        Path real = dir.resolve("real.txt");
        Path link = dir.resolve("link.txt");
        Files.writeString(real, "old");
        Files.createSymbolicLink(link, real.getFileName());

        AtomicFiles.writeString(link, "new");

        assertTrue(Files.isSymbolicLink(link), "симлинк не должен превратиться в обычный файл");
        assertEquals("new", Files.readString(real), "настоящий файл должен обновиться");
    }

    @Test
    void danglingChainCreatesTheDestination(@TempDir Path dir) throws Exception {
        Path first = Files.createSymbolicLink(dir.resolve("first"), Path.of("second"));
        Path second = Files.createSymbolicLink(dir.resolve("second"), Path.of("nested/real"));
        AtomicFiles.writeString(first, "saved");
        assertTrue(Files.isSymbolicLink(first));
        assertTrue(Files.isSymbolicLink(second));
        assertEquals("saved", Files.readString(dir.resolve("nested/real")));
    }

    @Test
    void filesystemRootIsAnIoError(@TempDir Path dir) throws Exception {
        Path link = Files.createSymbolicLink(dir.resolve("link"), dir.getRoot());
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> AtomicFiles.writeString(link, "invalid target"));
        assertTrue(Files.isSymbolicLink(link));
    }

    @Test
    void cyclicLinksAreNotReplaced(@TempDir Path dir) throws Exception {
        Path first = Files.createSymbolicLink(dir.resolve("first"), Path.of("second"));
        Path second = Files.createSymbolicLink(dir.resolve("second"), Path.of("first"));
        org.junit.jupiter.api.Assertions.assertThrows(java.nio.file.FileSystemLoopException.class,
                () -> AtomicFiles.writeString(first, "saved"));
        assertTrue(Files.isSymbolicLink(first));
        assertTrue(Files.isSymbolicLink(second));
    }
}
