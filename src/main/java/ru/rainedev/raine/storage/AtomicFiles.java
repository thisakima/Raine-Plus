package ru.rainedev.raine.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** Complete the new file before replacing the previous version. */
public final class AtomicFiles {
    private AtomicFiles() {}

    /**
     * fsync родительской папки после rename. Без него «новый файл целиком
     * вместо старого» гарантировался только пока жива ОС: потеря питания
     * ровно между move и записью каталога откатывала имя к старому inode
     * (или пустому). На ФС без sync каталогов молча пропускаем.
     */
    private static void fsyncDirectory(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (Exception ignored) {
            // WINDOWS традиционно не даёт открыть каталог; на POSIX это работает
        }
    }

    public static void writeString(Path file, String content) throws IOException {
        Path target = file.toAbsolutePath();
        // Симлинк нельзя заменять обычным файлом: real-файл останется старым,
        // а все, кто читает его напрямую, увидят расхождение. Идём по ссылке;
        // для висячей ссылки разрешаем её назначение вручную.
        for (int links = 0; Files.isSymbolicLink(target); links++) {
            // toRealPath не разрешает цепочку с отсутствующим последним файлом.
            // Проходим все ссылки до него. Цикл оставляем нетронутым.
            if (links >= 40) throw new FileSystemLoopException(file.toString());
            target = target.resolveSibling(Files.readSymbolicLink(target));
        }
        Path parent = target.getParent();
        if (parent == null) throw new FileSystemException(file.toString(), null, "Expected a file, got a filesystem root");
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, ".raine-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = StandardCharsets.UTF_8.encode(content);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            // ФС без поддержки ATOMIC_MOVE (часть сетевых/чужих ФС): падаем
            // в обычный move в том же каталоге — он всё равно поверх старого
            // файла, а не потерянная запись. Раньше исключение уходило вызывающим
            // как «сохранить не удалось» при живом месте на диске.
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            fsyncDirectory(parent);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
