package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Пустой индекс при непустой папке — не «все файлы сироты».
 * <p>
 * Сверка удаляет файлы без записи в индексе, но обрезанный или недописанный
 * индекс выглядит ровно так же. Один сбой записи не должен стирать коробку.
 */
class MemeIndexRecoveryTest {

    @TempDir
    Path dir;

    @Test
    void emptyIndexDoesNotWipeExistingMemes() throws Exception {
        Files.writeString(dir.resolve("funny.jpg"), "jpeg-bytes");
        Files.writeString(dir.resolve("cat.gif"), "gif-bytes");
        // индекс обрезан или недописан: сам файл на месте, но пустой. Без
        // index.txt загрузка заканчивается до сверки, и предохранитель
        // «пустой индекс — не значит "все сироты"» вообще не выполнялся
        Files.writeString(dir.resolve("index.txt"), "");

        MemeLibrary library = new MemeLibrary(dir, null, path -> "");

        assertTrue(Files.exists(dir.resolve("funny.jpg")),
                "обрезанный индекс не должен стирать мемы");
        assertTrue(Files.exists(dir.resolve("cat.gif")), "и второй тоже");
        assertTrue(library.isEmpty(), "но и не должен выдумывать записи");
    }

    @Test
    void missingIndexDoesNotWipeExistingMemesEither() throws Exception {
        Files.writeString(dir.resolve("funny.jpg"), "jpeg-bytes");
        // индекс потерялся совсем — файлы на месте
        MemeLibrary library = new MemeLibrary(dir, null, path -> "");

        assertTrue(Files.exists(dir.resolve("funny.jpg")),
                "без индекса файлы тоже должны остаться на месте");
        assertTrue(library.isEmpty(), "и выдумывать записи неоткуда");
    }

    @Test
    void realOrphansAreStillCleanedWhenIndexHasContent() throws Exception {
        Files.writeString(dir.resolve("index.txt"), "kept.jpg\tсмешная картинка\n");
        Files.writeString(dir.resolve("kept.jpg"), "jpeg-bytes");
        Files.writeString(dir.resolve("stray.jpg"), "jpeg-bytes");

        MemeLibrary library = new MemeLibrary(dir, null, path -> "");

        assertTrue(Files.exists(dir.resolve("kept.jpg")), "записанный мем остаётся");
        assertTrue(Files.notExists(dir.resolve("stray.jpg")), "настоящая сирота убирается");
        assertTrue(library.list().contains("kept.jpg"), library.list());
    }

    @Test
    void unrelatedFilesAreNotOrphanedMemes() throws Exception {
        Files.writeString(dir.resolve("index.txt"), "kept.jpg\tописание\n");
        Files.writeString(dir.resolve("kept.jpg"), "jpeg");
        Path notes = Files.writeString(dir.resolve("notes.txt"), "заметки");
        Path backup = Files.writeString(dir.resolve("index.txt.bak"), "резервная копия");
        new MemeLibrary(dir, null, file -> "");
        assertTrue(Files.exists(notes));
        assertTrue(Files.exists(backup));
    }
}
