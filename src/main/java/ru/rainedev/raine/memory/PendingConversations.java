package ru.rainedev.raine.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.Message;

/**
 * Разговор, который не удалось пересказать в дневник, ждёт на диске.
 * <p>
 * Пересказ делает модель, а модель — за сетью. Оборвалась связь на остановке —
 * и день, прожитый в оперативной памяти, исчезал вместе с процессом. Здесь он
 * ложится сырым и разбирается при следующем запуске; в худшем случае его можно
 * прочитать глазами — файл человекочитаемый.
 */
public final class PendingConversations {

    private static final Logger log = LoggerFactory.getLogger(PendingConversations.class);

    // После успешного разбора файл удаляется. Не принимаем первое значение
    // повреждённого файла за целую запись и не выбираем последнее из двух полей.
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());

    private final Path dir;

    public PendingConversations(Path dir) {
        this.dir = dir;
    }

    /** Отложить разговор целиком — со всеми вызовами инструментов, как он был.
     *  @return путь к отложенному файлу, чтобы убрать его после успешного
     *  сохранения; null, если отложить не удалось. */
    public Path keep(List<Message> conversation) {
        if (conversation.isEmpty()) {
            return null;
        }
        try {
            Files.createDirectories(dir);
            Path file = dir.resolve(System.currentTimeMillis() + "-" + java.util.UUID.randomUUID() + ".json");
            ru.rainedev.raine.storage.AtomicFiles.writeString(file,
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(conversation));
            log.info("Разговор отложен до лучшей связи: {}", file.getFileName());
            return file;
        } catch (IOException | RuntimeException e) {
            // дальше спасать нечем: этот разговор действительно потерян.
            // Бросать нельзя: keep зовут из обработчиков сбоя, и исключение
            // отсюда гасило цикл жизни целиком — на ровном месте
            log.error("Разговор не удалось отложить", e);
            return null;
        }
    }

    // Содержимое остаётся обычным массивом сообщений. Атомарное переименование
    // позволяет после перезапуска продолжить с дневника, не меняя свежие заметки.
    private static final String NOTES_SAVED = ".notes-saved.json";

    boolean notesSaved(Path file) {
        return file.getFileName().toString().endsWith(NOTES_SAVED);
    }

    Path markNotesSaved(Path file) {
        if (file == null || notesSaved(file)) return file;
        String name = file.getFileName().toString();
        Path marked = file.resolveSibling(name.substring(0, name.length() - ".json".length()) + NOTES_SAVED);
        try {
            // Оба имени в одном каталоге. Чужую запись с таким именем не заменяем.
            return Files.move(file, marked);
        } catch (IOException failure) {
            log.warn("Не удалось отметить обновление заметок для {}: {}", name, failure.getMessage());
            return file;
        }
    }

    public void keepFailure(String notification, List<Message> context, String reason) {
        keepFailure(notification, context, reason, true, false);
    }

    public Path keepFailure(String notification, List<Message> context, String reason, boolean ownText, boolean impulse) {
        return keepFailure(notification, context, reason, ownText, impulse, null);
    }

    public Path keepFailure(String notification, List<Message> context, String reason, boolean ownText,
                            boolean impulse, ReplyReminder reminder) {
        try {
            Path file = dir.resolve("failed-notifications").resolve(System.currentTimeMillis()
                    + "-" + java.util.UUID.randomUUID() + ".json");
            var data = MAPPER.createObjectNode();
            data.put("notification", notification);
            data.put("reason", reason);
            data.put("ownText", ownText);
            data.put("impulse", impulse);
            if (reminder != null) data.set("reminder", MAPPER.valueToTree(reminder));
            data.set("context", MAPPER.valueToTree(context));
            ru.rainedev.raine.storage.AtomicFiles.writeString(file,
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data));
            log.warn("Необработанное уведомление сохранено: {}", file);
            return file;
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException("Не удалось сохранить уведомление", failure);
        }
    }

    /** Одно несостоявшееся уведомление как оно легло на диск. */
    public record FailedNotification(String notification, String reason, List<Message> context,
                                     boolean ownText, boolean impulse, ReplyReminder reminder) {}

    /**
     * Необработанные уведомления, самое давнее первым. Раньше папку
     * {@code failed-notifications} никто не читал: уведомление, не доставшееся
     * циклу (переполнение очереди, сбой момента, остановка), терялось навсегда,
     * хотя комментарий в LifeLoop обещал «разберёт позже».
     */
    public java.util.List<Path> waitingFailures() {
        Path failures = dir.resolve("failed-notifications");
        if (!Files.isDirectory(failures)) {
            return java.util.List.of();
        }
        try (Stream<Path> files = Files.list(failures)) {
            return files.filter(file -> file.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(Path::getFileName))
                    .toList();
        } catch (IOException | java.io.UncheckedIOException e) {
            log.warn("Не удалось заглянуть в необработанные уведомления: {}", e.getMessage());
            return java.util.List.of();
        }
    }

    /** Читает одно отложенное failure-уведомление; битый файл — пусто, не исключение. */
    public java.util.Optional<FailedNotification> readFailure(Path file) {
        com.fasterxml.jackson.databind.JsonNode node;
        try {
            node = MAPPER.readTree(file.toFile());
        } catch (IOException | RuntimeException e) {
            log.warn("Необработанное уведомление {} не читается: {}", file.getFileName(), e.getMessage());
            return java.util.Optional.empty();
        }
        if (node == null || !node.path("notification").isTextual()) {
            return java.util.Optional.empty();
        }
        // Контекст — вспомогательное поле. Если он побился, само уведомление
        // всё равно надо разобрать: раньше битый context ронял чтение целиком,
        // и уведомление навсегда оставалось в папке (или терялось при уборке).
        java.util.List<Message> context;
        try {
            context = node.hasNonNull("context")
                    ? MAPPER.convertValue(node.get("context"), new TypeReference<List<Message>>() {})
                    : java.util.List.of();
        } catch (RuntimeException e) {
            log.warn("Контекст необработанного уведомления {} не читается, разбираю без него: {}",
                    file.getFileName(), e.getMessage());
            context = java.util.List.of();
        }
        ReplyReminder reminder = null;
        if (node.hasNonNull("reminder")) {
            try {
                reminder = MAPPER.convertValue(node.get("reminder"), ReplyReminder.class);
            } catch (IllegalArgumentException e) {
                log.warn("Повреждена ссылка на напоминание в {}", file.getFileName());
                return java.util.Optional.empty();
            }
        }
        return java.util.Optional.of(new FailedNotification(
                node.get("notification").asText(""),
                node.path("reason").asText(""),
                context == null ? List.of() : context.stream()
                        .filter(message -> message != null && message.role() != null).toList(),
                node.path("ownText").asBoolean(true), node.path("impulse").asBoolean(false), reminder));
    }

    /** @return отложенное, самое давнее первым */
    public List<Path> waiting() {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(file -> file.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(Path::getFileName))
                    .toList();
        } catch (IOException | java.io.UncheckedIOException e) {
            log.warn("Не удалось заглянуть в отложенные разговоры: {}", e.getMessage());
            return List.of();
        }
    }

    public List<Message> read(Path file) {
        try {
            // JSON "null" разбирается без исключения: вернуть null значило бы
            // уронить rememberPending() на isEmpty() и оставить остальные
            // отложенные разговоры неразобранными до перезапуска
            List<Message> messages = MAPPER.readValue(file.toFile(), new TypeReference<List<Message>>() {});
            // Jackson допускает [null] и [{}]. Такой разговор нельзя отправить
            // модели, иначе его сбой блокирует разбор всех следующих файлов.
            if (messages == null || messages.stream().anyMatch(m -> m == null || m.role() == null)) {
                return List.of();
            }
            return messages;
        } catch (IOException | RuntimeException e) {
            log.warn("Отложенный разговор {} не читается: {}", file.getFileName(), e.getMessage());
            return List.of();
        }
    }

    /** Разобранное убираем: иначе оно будет пересказываться каждый запуск.
     *  null (не отложилось) — тихо, файл удалять не нужно. */
    public void done(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Отложенный разговор {} не удалился: {}", file.getFileName(), e.getMessage());
        }
    }
}
