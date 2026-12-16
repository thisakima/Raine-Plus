package ru.rainedev.raine.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.storage.AtomicFiles;

/**
 * Чтение настроек с оглядкой на человека, который потом будет их править.
 * <p>
 * Три вещи, которых не даёт обычный {@link Properties}:
 * <ul>
 *   <li>каждая настройка объявляется вместе с пояснением, и недостающие
 *       дописываются в файл — после обновления видно, что появилось нового,
 *       а не приходится искать это в исходниках;</li>
 *   <li>незнакомый ключ не проходит молча: опечатка в имени иначе выглядит
 *       как «настройка не работает» без единого следа;</li>
 *   <li>обязательное значение требуется с внятным объяснением, где его взять.</li>
 * </ul>
 */
public final class Settings {

    private static final Logger log = LoggerFactory.getLogger(Settings.class);

    /** Что за настройка, чтобы дописать её в файл с пояснением. */
    private record Known(String comment, String fallback) {}

    private final Properties props;
    private final Path file;
    private final Map<String, Known> known = new LinkedHashMap<>();

    public Settings(Properties props, Path file) {
        this.props = props;
        this.file = file;
    }

    public static Settings read(Path file) {
        Properties props = new Properties();
        if (Files.exists(file)) {
            try (var in = Files.newBufferedReader(file)) {
                in.mark(1);
                if (in.read() != '\uFEFF') in.reset();
                props.load(in);
            } catch (IOException e) {
                throw new UncheckedIOException("Не удалось прочитать " + file, e);
            }
        }
        return new Settings(props, file);
    }

    /**
     * @param comment пояснение, которое попадёт в файл рядом с настройкой
     */
    public String get(String key, String fallback, String comment) {
        known.put(key, new Known(comment, fallback));
        String env = System.getenv("RAINE_" + key.toUpperCase(java.util.Locale.ROOT));
        if (env != null && !env.isBlank()) {
            return env.strip();
        }
        String value = props.getProperty(key, fallback);
        // «ключ=» с пустым значением означает «вернуть дефолт», а не «пустую
        // строку»: иначе voice_base_url= молча ломал синтез речи
        if (value == null || value.isBlank()) {
            return fallback;
        }
        // Properties хранит хвостовые пробелы значения как есть: случайно
        // оставленный после «llm_model=model » пробел уезжал в запрос целиком
        return value.strip();
    }

    /**
     * Настройка, чей дефолт взят из другой настройки (обычно llm_base_url/
     * llm_api_key). Возвращает унаследованное значение, но в sync() пишет
     * пустую строку: иначе в файл попадал бы реальный ключ/адрес и навсегда
     * привязывал бы синтез/слух к старому провайдеру.
     */
    public String getInherited(String key, String inherited, String comment) {
        String value = get(key, inherited, comment);
        known.put(key, new Known(comment, ""));
        return value;
    }

    /**
     * Значение, где явно заданная пустота тоже осмысленна: пустая строка в
     * файле (или RAINE_* в окружении) значит «нет значения», а не «как по
     * умолчанию». Нужно немногим настройкам вроде фамилии и дня рождения:
     * там «пусто — не упоминается» нельзя получить, если пустое всегда
     * подменяется дефолтом.
     */
    public String getAllowingBlank(String key, String fallback, String comment) {
        known.put(key, new Known(comment, fallback));
        String env = System.getenv("RAINE_" + key.toUpperCase(java.util.Locale.ROOT));
        if (env != null) {
            return env.strip();
        }
        return props.containsKey(key) ? props.getProperty(key, "").strip() : fallback;
    }

    /** Register an option owned and interpreted by another process. */
    public void external(String key) {
        known.put(key, new Known("", null));
    }

    public int integer(String key, int fallback, String comment) {
        return integer(key, fallback, comment, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    /**
     * Целая настройка с семантическим диапазоном. Раньше диапазоном был только
     * int: опечатка вида {@code diary_min_relatedness=80} (проценты вместо
     * доли) или {@code context_token_limit=0} проходила молча и превращала
     * фичу в зомби-режим (пустой recall, цикл без вызовов модели) вместо
     * честной ошибки старта.
     */
    public int integer(String key, int fallback, String comment, long minInclusive, long maxInclusive) {
        try {
            // приведение double→int за пределами диапазона молча заворачивается:
            // 3_000_000_000 превращалось в отрицательное число, и предел
            // контекста/шагов становился бессмысленным вместо ошибки
            long rounded = Math.round(Double.parseDouble(number(key, String.valueOf(fallback), comment)));
            if (rounded > Integer.MAX_VALUE || rounded < Integer.MIN_VALUE) {
                throw new IllegalStateException("Настройка " + key + " вне допустимого диапазона: " + rounded);
            }
            if (rounded < minInclusive || rounded > maxInclusive) {
                throw new IllegalStateException("Настройка " + key + " должна быть от "
                        + minInclusive + " до " + maxInclusive + ", а задано " + rounded);
            }
            return (int) rounded;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Настройка " + key + " не число: " + e.getMessage(), e);
        }
    }

    public long number(String key, long fallback, String comment) {
        return number(key, fallback, comment, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    /** Целая (64-бит) настройка с семантическим диапазоном. */
    public long number(String key, long fallback, String comment, long minInclusive, long maxInclusive) {
        try {
            // Дробная запись в целой настройке — обычная опечатка («40000.0»,
            // «0.5e5»): Long.parseLong на ней падал, хотя значение читается
            // однозначно. Берём целую часть, но так же проверяем диапазон.
            String value = number(key, String.valueOf(fallback), comment).strip();
            long result;
            try {
                result = Long.parseLong(value);
            } catch (NumberFormatException notIntegral) {
                // double не различает соседние целые за 2^53. Оставляем
                // прежнее усечение дробной части, сохраняя все цифры long.
                var parsed = new java.math.BigDecimal(value);
                // Диапазон проверяем по исходному числу, а не по усечённому:
                // иначе 10.9 при max=10 проходило как 10.
                if (parsed.compareTo(java.math.BigDecimal.valueOf(minInclusive)) < 0
                        || parsed.compareTo(java.math.BigDecimal.valueOf(maxInclusive)) > 0) {
                    throw new IllegalStateException("Настройка " + key + " должна быть от "
                            + minInclusive + " до " + maxInclusive + ", а задано " + value);
                }
                result = parsed.longValue();
            }
            if (result < minInclusive || result > maxInclusive) {
                throw new IllegalStateException("Настройка " + key + " должна быть от "
                        + minInclusive + " до " + maxInclusive + ", а задано " + result);
            }
            return result;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Настройка " + key + " не число: " + e.getMessage(), e);
        }
    }

    public double fraction(String key, double fallback, String comment) {
        return fraction(key, fallback, comment, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY);
    }

    /**
     * Дробная настройка с семантическим диапазоном. NaN/Infinity отсекаются
     * внутри {@code number()}; диапазон ловит главный класс опечаток —
     * проценты вместо доли ({@code diary_min_relatedness=80} при максимуме 1)
     * и отрицательные пороги/температуры.
     */
    public double fraction(String key, double fallback, String comment, double minInclusive, double maxInclusive) {
        try {
            double value = Double.parseDouble(number(key, String.valueOf(fallback), comment));
            if (!Double.isFinite(value) || value < minInclusive || value > maxInclusive) {
                throw new IllegalStateException("Настройка " + key + " должна быть от "
                        + minInclusive + " до " + maxInclusive + ", а задано " + value);
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Настройка " + key + " не число: " + e.getMessage(), e);
        }
    }

    public boolean flag(String key, boolean fallback, String comment) {
        String value = get(key, String.valueOf(fallback), comment);
        if (value == null || value.isBlank()) return fallback;
        return switch (value.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalStateException("Параметр '" + key + "' должен быть true или false");
        };
    }

    public Path path(String key, String fallback, String comment) {
        String value = get(key, fallback, comment);
        return Path.of(value == null || value.isBlank() ? fallback : value);
    }

    public java.time.LocalTime time(String key, String fallback, String comment) {
        String value = get(key, fallback, comment);
        return java.time.LocalTime.parse(value == null || value.isBlank() ? fallback : value);
    }

    /** Значение, без которого запускаться бессмысленно. */
    public String require(String key, String comment) {
        String value = get(key, null, comment);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Не задан параметр '" + key + "' (" + comment + "). Добавь его в " + file
                            + " или задай переменную RAINE_" + key.toUpperCase(java.util.Locale.ROOT));
        }
        return value;
    }

    /** Число, у которого пустая строка означает «как раньше». */
    private String number(String key, String fallback, String comment) {
        String value = get(key, fallback, comment);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            double parsed = Double.parseDouble(value);
            // NaN и бесконечности парсятся как числа, но настройками быть не могут:
            // Math.round(NaN) дал бы 0, а дробный порог NaN сделал бы все сравнения ложными
            if (!Double.isFinite(parsed)) {
                throw new NumberFormatException(value);
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                    "Параметр '" + key + "' должен быть числом, а задано \"" + value + "\"");
        }
    }

    /**
     * Дописывает в файл настройки, которых там ещё нет, и жалуется на те,
     * которых не знает. Вызывается после того, как все настройки прочитаны.
     */
    public void sync() {
        for (String key : props.stringPropertyNames()) {
            if (!known.containsKey(key)) {
                log.warn("Неизвестная настройка '{}' в {} — опечатка? Она ни на что не влияет.", key, file);
            }
        }

        List<String> missing = new ArrayList<>();
        for (var entry : known.entrySet()) {
            if (props.containsKey(entry.getKey()) || entry.getValue().fallback() == null) {
                continue;
            }
            // ключ задан через RAINE_* env: в файл писать fallback нельзя —
            // пользователь бы видел значение, которое не действует
            String env = System.getenv("RAINE_" + entry.getKey().toUpperCase(java.util.Locale.ROOT));
            if (env != null && !env.isBlank()) {
                continue;
            }
            missing.add("");
            missing.add("# " + entry.getValue().comment());
            missing.add(entry.getKey() + "=" + entry.getValue().fallback());
        }
        if (missing.isEmpty() || !Files.exists(file)) {
            return;
        }
        try {
            List<String> block = new ArrayList<>();
            block.add("");
            block.add("# --- добавлено при запуске " + java.time.LocalDate.now() + " ---");
            block.addAll(missing);
            // атомарно (уникальный tmp + move): LiveConfig перечитывает файл каждые 30 с и
            // может поймать дописанную половину строки, если писать в APPEND; фиксированное
            // имя tmp опасно при параллельных sync — потоки перетирали бы общий tmp-файл
            java.util.List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            lines.addAll(block);
            AtomicFiles.writeString(file,
                    String.join(System.lineSeparator(), lines).concat(System.lineSeparator()));
            log.info("В {} дописано новых настроек: {}", file, missing.size() / 3);
        } catch (IOException e) {
            // не повод не запускаться: настройки уже прочитаны
            log.warn("Не удалось дописать настройки в {}: {}", file, e.getMessage());
        }
    }
}
