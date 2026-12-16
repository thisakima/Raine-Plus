package ru.rainedev.raine.llm;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.storage.AtomicFiles;

/**
 * Полная запись разговора с моделью: что ушло и что вернулось.
 * <p>
 * В обычный журнал попадают только мысли и действия, а когда она отвечает
 * странно, разбираться приходится именно в запросе целиком: какой был
 * системный промпт, что подмешалось из памяти, какие инструменты были
 * доступны. Держать это в голове невозможно, а стоит запись копейки.
 */
public final class Transcript {

    private static final Logger log = LoggerFactory.getLogger(Transcript.class);

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private static volatile Path directory = Path.of("logs", "llm");
    // В тестах журнал выключен системным свойством: иначе каждый прогон
    // писал свои запросы в настоящий logs/llm и его trim() удалял живые
    // расшифровки пользователя.
    private static volatile boolean enabled =
            !"false".equalsIgnoreCase(System.getProperty("raine.transcript", "true"));

    private Transcript() {}

    public static void directory(Path where) {
        directory = where;
    }

    public static void enabled(boolean value) {
        enabled = value;
    }

    /** Пишет пару «запрос — ответ» двумя файлами с общей отметкой времени. */
    public static void save(JsonNode request, String response) {
        if (!enabled) {
            return;
        }
        savePair(directory, request, response);
    }

    static synchronized void savePair(Path dir, JsonNode request, String response) {
        // миллисекунды не гарантируют уникальность: два вызова в одну мс
        // перезаписывали бы друг друга
        String stamp = LocalDateTime.now().format(STAMP) + "-"
                + java.util.UUID.randomUUID().toString().substring(0, 8);
        try {
            // Файлы содержат личную переписку. На POSIX временный файл
            // AtomicFiles доступен только владельцу и заменяется целиком.
            AtomicFiles.writeString(dir.resolve(stamp + ".0request.json"), request.toPrettyString());
            AtomicFiles.writeString(dir.resolve(stamp + ".1response.json"), response);
            // trim ПОСЛЕ записи: раньше он резал до 400 и тут же добавлял
            // новую пару, поэтому в каталоге всегда оставалась 401
            trim(dir);
        } catch (IOException | RuntimeException e) {
            // запись разговора — удобство, а не условие работы; runtime сюда
            // попадает из Files.list при сбое каталога (UncheckedIOException)
            log.debug("Не удалось записать разговор с моделью: {}", e.getMessage());
        }
    }

    /**
     * Держит каталог в пределах {@link #MAX_TRANSCRIPTS} пар: при 20+ шагах
     * на уведомление без подрезки каталог рос бесконечно годами.
     */
    private static final int MAX_TRANSCRIPTS = 400;

    private static void trim(Path dir) {
        try (var files = Files.list(dir)) {
            // сироты: JVM умер между записью request и response — у пары нет
            // request-половины, trim её не видел, а response копился бы вечно.
            // Отдельный проход: стрим из try-with-resources одноразовый.
            files.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".1response.json"))
                    .forEach(orphan -> {
                        String name = orphan.getFileName().toString()
                                .replace(".1response.json", ".0request.json");
                        if (!Files.exists(dir.resolve(name))) {
                            try {
                                Files.deleteIfExists(orphan);
                            } catch (IOException ignored) {
                            }
                        }
                    });
        } catch (IOException | RuntimeException e) {
            log.debug("Не удалось подрезать журнал разговоров: {}", e.getMessage());
        }
        try (var files = Files.list(dir)) {
            var sorted = files.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".0request.json"))
                    .sorted()
                    .toList();
            int extra = sorted.size() - MAX_TRANSCRIPTS;
            for (int i = 0; i < extra; i++) {
                String name = sorted.get(i).getFileName().toString().replace(".0request.json", "");
                Files.deleteIfExists(dir.resolve(name + ".0request.json"));
                Files.deleteIfExists(dir.resolve(name + ".1response.json"));
            }
        } catch (IOException | RuntimeException e) {
            log.debug("Не удалось подрезать журнал разговоров: {}", e.getMessage());
        }
    }
}
