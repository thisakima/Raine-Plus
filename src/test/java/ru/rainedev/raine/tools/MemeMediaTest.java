package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Коробка мемов: разбор вложения и защита каталога.
 * <p>
 * Обе вещи несут риск: неверно опознанное вложение означает, что модель
 * «сохранила» пустоту, а неверно проверенное имя файла — чтение или отправка
 * чего угодно с диска.
 */
class MemeMediaTest {

    private static Integer mediaFileId(TdApi.MessageContent content) throws Exception {
        Method method = MemeLibrary.class.getDeclaredMethod("mediaFileId", TdApi.MessageContent.class);
        method.setAccessible(true);
        return (Integer) method.invoke(null, content);
    }

    private static TdApi.File file(int id) {
        TdApi.File file = new TdApi.File();
        file.id = id;
        return file;
    }

    @Test
    void photoUsesLargestSizeAndSurvivesNullEntries() throws Exception {
        TdApi.PhotoSize small = new TdApi.PhotoSize();
        small.photo = file(10);
        TdApi.PhotoSize large = new TdApi.PhotoSize();
        large.photo = file(30);

        TdApi.Photo photo = new TdApi.Photo();
        photo.sizes = new TdApi.PhotoSize[] {small, large};
        TdApi.MessagePhoto content = new TdApi.MessagePhoto();
        content.photo = photo;
        assertEquals(30, mediaFileId(content), "берём самый крупный вариант");

        // TDLib отдаёт массивы с опциональными элементами: последний может быть null
        photo.sizes = new TdApi.PhotoSize[] {small, null};
        assertEquals(10, mediaFileId(content));

        // размер без файла — тоже не повод падать
        TdApi.PhotoSize empty = new TdApi.PhotoSize();
        photo.sizes = new TdApi.PhotoSize[] {small, empty};
        assertEquals(10, mediaFileId(content));

        // все пустые — вложения нет
        photo.sizes = new TdApi.PhotoSize[] {null, empty};
        assertNull(mediaFileId(content));
    }

    @Test
    void photoWithoutSizesHasNoMedia() throws Exception {
        TdApi.Photo photo = new TdApi.Photo();
        photo.sizes = new TdApi.PhotoSize[0];
        TdApi.MessagePhoto content = new TdApi.MessagePhoto();
        content.photo = photo;
        assertNull(mediaFileId(content));
    }

    @Test
    void animationFallsBackToThumbnail() throws Exception {
        TdApi.Animation animation = new TdApi.Animation();
        TdApi.MessageAnimation content = new TdApi.MessageAnimation();
        content.animation = animation;

        // без самого файла остаётся миниатюра
        TdApi.Thumbnail thumbnail = new TdApi.Thumbnail();
        thumbnail.file = file(77);
        animation.thumbnail = thumbnail;
        assertEquals(77, mediaFileId(content));

        // есть файл — он важнее миниатюры
        animation.animation = file(99);
        assertEquals(99, mediaFileId(content));
    }

    @Test
    void messageWithoutMediaIsNotAMeme() throws Exception {
        assertNull(mediaFileId(new TdApi.MessageText()));
        assertNull(mediaFileId(new TdApi.MessageDocument()));
    }

    @Test
    void onlyIndexedFilesLeaveTheBox(@TempDir Path dir) throws Exception {
        // имя приходит от модели: «../» вывело бы за пределы коробки
        MemeLibrary library = new MemeLibrary(dir, null, path -> "");
        Path inside = dir.resolve("kept.jpg");
        Files.write(inside, new byte[] {1, 2, 3});
        // файл, которого нет в индексе (сюда попадает и index.txt, и чужой файл)
        Files.write(dir.resolve("stranger.jpg"), new byte[] {4, 5});

        assertNull(library.resolve("stranger.jpg"), "не из коробки — не отдаём");
        assertNull(library.resolve("../kept.jpg"));
        assertNull(library.resolve("/etc/passwd"));
        assertNull(library.resolve("."));
        assertNull(library.resolve(""));
    }

    @Test
    void ordinarySavedMemeIsResolved(@TempDir Path dir) throws Exception {
        MemeLibrary library = new MemeLibrary(dir, null, path -> "");
        // кладём так, как это делает save(): файл + запись в индексе
        Path target = dir.resolve("1784651739-abcdef12.jpg");
        Files.write(target, new byte[] {1, 2, 3});
        var save = MemeLibrary.class.getDeclaredMethod("load");
        save.setAccessible(true);
        Files.writeString(dir.resolve("index.txt"), target.getFileName() + "\tсмешной кот\n");
        save.invoke(library);

        assertEquals(target, library.resolve(target.getFileName().toString()));
        assertFalse(library.isEmpty());
        assertTrue(library.list().contains("смешной кот"));
    }
}
