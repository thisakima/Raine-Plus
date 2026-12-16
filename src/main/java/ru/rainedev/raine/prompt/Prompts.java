package ru.rainedev.raine.prompt;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.Period;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import ru.rainedev.raine.config.Config;

/**
 * Промпты лежат обычными файлами снаружи jar, поэтому характер правится
 * без пересборки. В текстах встречаются плейсхолдеры вида ${CHARACTER_NAME}.
 */
public final class Prompts {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Prompts.class);

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Z_]+)}");

    /** Заголовок файла между строками "---" — комментарий для людей, модели он не нужен. */
    private static final Pattern HEADER = Pattern.compile("\\A---[ \\t]*\\R.*?^---[ \\t]*(?:\\R|\\z)", Pattern.DOTALL | Pattern.MULTILINE);

    private final Path dir;
    private final LocalDate birthday;
    private final Map<String, String> variables;

    public Prompts(Path dir, Config.Character character) {
        this.dir = dir;
        this.birthday = parseBirthday(character.birthday());
        this.variables = Map.of(
                "CHARACTER_NAME", nonNull(character.name()),
                "CHARACTER_SURNAME", nonNull(character.surname()),
                "CHARACTER_FULL_NAME", nonNull(character.fullName()),
                "CHARACTER_NICKNAME", nonNull(character.nickname()),
                "CHARACTER_BIRTHDAY", nonNull(character.birthday()),
                "CHARACTER_BIRTH_INFO", birthday == null ? "" : "I was born on " + birthday + ". ");
    }

    private static LocalDate parseBirthday(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            LocalDate birth = LocalDate.parse(value.strip());
            if (!birth.isAfter(LocalDate.now())) return birth;
        } catch (DateTimeParseException ignored) {
            // В профиле останется базовый возраст без даты рождения.
        }
        log.warn("Некорректная дата рождения в настройках");
        return null;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    /** Системный промпт с характером, манерой речи и подробной внешностью. */
    public String system(String suffix) {
        StringBuilder result = new StringBuilder(conversation())
                .append("\n\n<your_appearance>\n")
                .append(load("character_appearance.md"))
                .append("\n</your_appearance>\n");
        if (suffix != null && !suffix.isBlank()) {
            result.append(suffix);
        }
        return result.toString();
    }

    /** Базовая манера для всех собеседников и публичных сообщений. */
    public String conversation() {
        return load("character_base.md")
                + "\n\n<conversation_voice>\n" + load("messages_epilogue.md") + "\n</conversation_voice>\n\n"
                + load("system.md");
    }

    /**
     * Читает промпт, срезает служебный заголовок и подставляет переменные.
     * <p>
     * Файл читается каждый раз заново: правка характера подхватывается на ходу,
     * без перезапуска. Если файла рядом нет, он выкладывается из сборки — так
     * бот запускается «из коробки», а не падает на первом же промпте.
     */
    public String load(String fileName) {
        Path file = dir.resolve(fileName);
        if (!Files.exists(file)) {
            layOut(fileName, file);
        }
        String raw;
        try {
            raw = Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.nio.file.NoSuchFileException vanished) {
            // Файл исчез между exists() и чтением (гонка) или prompts/ — висячая
            // ссылка на недоступный каталог: layOut проиграл move, а чтение по
            // ссылке упало. Живой бот важнее: берём текст из сборки.
            log.warn("Промпт {} не читается ({}) — беру версию из сборки", file, vanished.getReason());
            raw = new String(bundledBytes(fileName), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Не найден промпт " + file, e);
        }
        String body = stripHeader(raw);
        if (body.isEmpty() && (fileName.equals("messages_epilogue.md")
                || fileName.equals("character_base.md") || fileName.equals("system.md"))) {
            log.warn("Промпт {} пуст, беру версию из сборки", file);
            body = stripHeader(new String(bundledBytes(fileName), java.nio.charset.StandardCharsets.UTF_8));
        }
        return substitute(body);
    }

    private static String stripHeader(String raw) {
        // BOM (редактор на Windows) иначе остаётся перед «---» и заголовок не срезается
        if (raw.startsWith("\uFEFF")) raw = raw.substring(1);
        return HEADER.matcher(raw).replaceFirst("").strip();
    }

    /** Промпт, читаемый в тот момент, когда он понадобится, а не при запуске. */
    public java.util.function.Supplier<String> lazy(String fileName) {
        return () -> load(fileName);
    }

    private void layOut(String fileName, Path file) {
        try {
            byte[] bundled = bundledBytes(fileName);
            Files.createDirectories(dir);
            // Атомарно (tmp + move без REPLACE_EXISTING): при первом запуске два
            // потока не пишут в один файл наперегонки, а читатель load() никогда
            // не видит недописанный промпт. Проигравший поток просто берёт файл соседа.
            Path tmp = Files.createTempFile(dir, ".raine-prompt-", ".tmp");
            boolean created = false;
            try {
                Files.write(tmp, bundled);
                try {
                    // Обычный move, а не ATOMIC_MOVE: POSIX rename с флагом
                    // ATOMIC_MOVE молча ПЕРЕЗАПИСЫВАЕТ существующий файл, и
                    // catch FileAlreadyExists был мёртвым. Без флага Java
                    // проверяет цель и бросает FileAlreadyExists.
                    Files.move(tmp, file);
                    created = true;
                } catch (FileAlreadyExistsException already) {
                    // другой поток выложил раньше — используем его версию
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            if (created) {
                log.info("Промпт {} выложен из сборки", file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось выложить промпт " + file, e);
        }
    }

    /** Текст промпта из ресурсов сборки; вызывается, только если рядом с jar его нет. */
    private static byte[] bundledBytes(String fileName) {
        try (var bundled = Prompts.class.getResourceAsStream("/prompts/" + fileName)) {
            if (bundled == null) {
                throw new IllegalStateException("Нет промпта " + fileName + ", и в сборке его тоже нет");
            }
            return bundled.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось прочитать промпт из сборки: " + fileName, e);
        }
    }

    private String substitute(String text) {
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value = name.equals("CHARACTER_AGE")
                    ? Integer.toString(birthday == null ? 19 : Period.between(birthday, LocalDate.now()).getYears())
                    : variables.get(name);
            if (value == null) {
                throw new IllegalStateException("В промпте встретилась неизвестная переменная ${" + name + "}");
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(result);
        return result.toString();
    }
}
