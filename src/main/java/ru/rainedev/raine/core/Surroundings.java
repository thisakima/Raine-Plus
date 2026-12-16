package ru.rainedev.raine.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Что вокруг: настоящее время, погода и сцена, которую сообщила сама модель.
 * <p>
 * Без этого она живёт вне мира — не знает, что сейчас ночь или что третий день
 * льёт дождь. Никакого распорядка дня по часам здесь больше нет: ни «в колледже
 * с 9 до 15:30», ни «дома вечером за ноутбуком». Где она и чем занята — знает
 * только она сама и говорит через сцену ({@code #update_current_scene});
 * код лишь показывает время/погоду фактом и повторяет её слова.
 */
public final class Surroundings {

    private static final Logger log = LoggerFactory.getLogger(Surroundings.class);

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private static final String[] WEEKDAYS = {
            "", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"
    };

    /**
     * Место и занятие из её собственной сцены. Распорядка по часам нет:
     * без сообщённой сцены место неизвестно (пустые строки), а не выдумано
     * из таблицы «колледж с девяти».
     */
    public record LocationActivity(String location, String activity,
                                   boolean isCollege, boolean isHome, boolean isTransit, boolean isNight) {
        public static LocationActivity unknown(LocalDateTime now) {
            return new LocationActivity("", "", false, false, false,
                    now.getHour() >= 22 || now.getHour() < 7);
        }
    }

    public record Scene(String location, String activity, Instant expiresAt) {}
    private volatile Scene reportedScene;

    public java.util.Optional<Scene> reportedAt(Instant now) {
        Scene scene = reportedScene;
        return scene != null && now.isBefore(scene.expiresAt())
                ? java.util.Optional.of(scene) : java.util.Optional.empty();
    }

    /** Её собственное сообщение о том, где она сейчас. Живёт до срока выше. */
    public void reportScene(String location, String activity, Instant now, Duration duration) {
        reportedScene = new Scene(location, activity, now.plus(duration));
    }

    /** Текущее место: только её сцена; без неё — неизвестно, а не таблица по часам. */
    public LocationActivity currentLocationActivity() {
        var scene = reportedAt(Instant.now());
        return scene.isPresent()
                ? sceneLocationActivity(scene.get(), LocalDateTime.now())
                : LocationActivity.unknown(LocalDateTime.now());
    }

    /** Совместимость: распорядка больше нет, возвращает неизвестное место. */
    public static LocationActivity locationActivityAt(LocalDateTime at) {
        return LocationActivity.unknown(at);
    }

    /** Погода меняется медленно — спрашивать чаще незачем. */
    private static final Duration WEATHER_FRESHNESS = Duration.ofMinutes(30);

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private final double latitude;
    private final double longitude;

    private volatile String weather = "";
    private volatile Instant weatherAsOf = Instant.EPOCH;
    private volatile Instant weatherAttemptAt = Instant.EPOCH;

    public Surroundings(double latitude, double longitude) {
        this.latitude = latitude;
        this.longitude = longitude;
    }

    /** @deprecated вокруг теперь всегда включено: состояние не выключается конфигом. */
    @Deprecated(forRemoval = false, since = "модель решает сама")
    public Surroundings(boolean enabled, double latitude, double longitude) {
        this(latitude, longitude);
    }

    public boolean enabled() {
        return true;
    }

    /** Дополнение к системному промпту — короткое, оно читается каждый раз. */
    public String asPromptSuffix() {
        return suffix(true);
    }

    /**
     * То же состояние, но без погоды. Нужно там, где ждать сеть нельзя:
     * например, пока телефон звонит и решение «брать ли трубку» должно быть
     * принято сейчас, а не через пятнадцать секунд таймаута прогноза.
     */
    public String asPromptSuffixWithoutWeather() {
        return suffix(false);
    }

    private String suffix(boolean withWeather) {
        java.time.LocalDateTime nowDT = java.time.LocalDateTime.now();
        LocalTime now = nowDT.toLocalTime();
        java.time.DayOfWeek dow = nowDT.getDayOfWeek();
        StringBuilder out = new StringBuilder("<around_you>\nNow: ")
                .append(WEEKDAYS[dow.getValue()]).append(", ")
                .append(partOfDay(now)).append(", ").append(TIME.format(now))
                .append('.');

        if (withWeather) {
            String outside = currentWeather();
            if (!outside.isEmpty()) {
                out.append(" Outside: ").append(outside).append('.');
            }
        }

        var reported = reportedAt(Instant.now());
        if (reported.isPresent()) {
            Scene scene = reported.get();
            out.append("\nRight now you are: ").append(scene.location())
                    .append(" — ").append(scene.activity()).append('.');
            LocationActivity where = sceneLocationActivity(scene, nowDT);
            appendDevice(out, where, scene);
            String feel = howYouFeel(where);
            if (!feel.isEmpty()) out.append('\n').append(feel);
        } else {
            // без её сцены место не выдумываем: время само по себе не говорит,
            // где она и чем занята
            out.append("\nWhere you are right now is whatever you've told yourself in your notes and scene — "
                    + "the time alone doesn't say where you are or how you feel.");
        }
        return out.append("\n</around_you>\n").toString();
    }

    /**
     * Подсказка устройства по её сцене: дома — ноутбук, вне дома — телефон.
     * Без сцены подсказки нет: код не знает, где она.
     */
    private static void appendDevice(StringBuilder out, LocationActivity where, Scene scene) {
        if (scene == null) return;
        // «дома» — то же определение, что у isHome() выше (квартира, комната,
        // постель): отдельная проверка только по «дом/home» называла её
        // вышедшей из дома, когда она писала «в своей комнате»
        boolean home = where.isHome();
        if (home) {
            if (where.isNight()) {
                out.append(" It's late and you're home in bed with the phone; the laptop is closed for today.");
            } else {
                out.append(" You're at the laptop: the browser is your life right now — Telegram Web in a tab, "
                        + "VK, TikTok, deepseek, whatever you're into; the phone lies nearby charging. "
                        + "If it can be done in the browser, that's where you do it.");
            }
        } else {
            out.append(" You're out: the phone in your hand is your Telegram and your scrolling; "
                    + "the laptop is off at home. Only when something needs a proper look do you "
                    + "think you'll dig into it on the laptop later.");
        }
    }

    /** Сцена словами: дома она, на учёбе, в пути или вне дома — по её формулировке. */
    static LocationActivity sceneLocationActivity(Scene scene, LocalDateTime now) {
        String place = scene.location() == null ? "" : scene.location().toLowerCase(java.util.Locale.ROOT);
        boolean home = place.contains("дом") || place.contains("home") || place.contains("квартир")
                || place.contains("комнат") || place.contains("постел") || place.contains("bed");
        boolean college = place.contains("колледж") || place.contains("универ") || place.contains("учёб")
                || place.contains("учеб") || place.contains("college") || place.contains("school");
        boolean transit = place.contains("пути") || place.contains("дорог") || place.contains("автобус")
                || place.contains("метро") || place.contains("поезд") || place.contains("transit");
        boolean night = now.getHour() >= 22 || now.getHour() < 7;
        return new LocationActivity(scene.location(), scene.activity(),
                college, home, transit, night);
    }

    /** Совместимость: распорядка больше нет — сцену словами даёт сама сцена. */
    static String routineEnglish(LocationActivity where) {
        if (where.location() != null && !where.location().isBlank()) {
            return where.location() + (where.activity() == null || where.activity().isBlank()
                    ? "" : ", " + where.activity());
        }
        return "wherever you are right now";
    }

    /**
     * Как она себя чувствует — по месту из её сцены, а не по часу.
     * Тело и усталость сообщают Mood/Body/Disposition; здесь только
     * физика места (телефон под партой, палец в транспорте).
     */
    static String howYouFeel(LocationActivity where) {
        if (where.isCollege()) {
            return "Body: phone under the desk, replies come slowly and short if you're in class.";
        }
        if (where.isTransit()) {
            return "Body: on the move, typing with one thumb — short and typo-prone.";
        }
        return "";
    }

    /** Совместимость со старым вызовом (час + место): час больше не решает. */
    static String howYouFeel(LocalTime now, LocationActivity where) {
        return howYouFeel(where);
    }

    static String partOfDay(LocalTime time) {
        int hour = time.getHour();
        if (hour < 5) {
            return "late night";
        }
        if (hour < 11) {
            return "morning";
        }
        if (hour < 17) {
            return "afternoon";
        }
        if (hour < 23) {
            return "evening";
        }
        return "night";
    }

    private String currentWeather() {
        Instant now = Instant.now();
        if (Duration.between(weatherAsOf, now).compareTo(WEATHER_FRESHNESS) < 0
                || Duration.between(weatherAttemptAt, now).compareTo(WEATHER_FRESHNESS) < 0) {
            return weather;
        }
        weatherAttemptAt = now;
        try {
            String url = ("https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s"
                    + "&current=temperature_2m,weather_code").formatted(latitude, longitude);
            var response = ru.rainedev.raine.storage.BoundedRead.sendText(http,
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).GET().build(),
                    1024L * 1024, "Ответ погоды");
            if (response.statusCode() / 100 != 2) {
                return weather;
            }
            JsonNode root = mapper.readTree(response.body());
            if (root == null) return weather;
            JsonNode current = root.path("current");
            // 200 с пустым/чужим телом — не повод выдумывать «0°, неясно»:
            // отсутствующая температура или код означают «погода неизвестна»,
            // а не факт о мире, который уедет в промпт
            JsonNode temperatureNode = current.path("temperature_2m");
            JsonNode codeNode = current.path("weather_code");
            if (!temperatureNode.isNumber() || !codeNode.isInt()) {
                return weather;
            }
            int temperature = (int) Math.round(temperatureNode.doubleValue());
            weather = "%s, %+d".formatted(describe(codeNode.asInt()), temperature);
            weatherAsOf = Instant.now();
            log.debug("Погода обновлена: {}", weather);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("Погода недоступна: {}", e.getMessage());
        }
        return weather;
    }

    /** Коды погоды по стандарту, которым отвечает служба прогноза. */
    static String describe(int code) {
        return switch (code) {
            case 0 -> "clear";
            case 1, 2 -> "partly cloudy";
            case 3 -> "overcast";
            case 45, 48 -> "fog";
            case 51, 53, 55, 56, 57 -> "drizzle";
            case 61, 63, 80, 81 -> "rain";
            case 65, 82 -> "heavy rain";
            case 66, 67 -> "freezing rain";
            case 71, 73, 75, 77, 85, 86 -> "snow";
            case 95, 96, 99 -> "a thunderstorm";
            default -> "unclear weather";
        };
    }
}
