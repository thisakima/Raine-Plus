package ru.rainedev.raine.browser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.storage.AtomicFiles;

/**
 * «Вернусь к вкладке позже» — её собственное решение, запомненное кодом.
 * <p>
 * Промпт давно советует «come back to the tab in a few minutes», но без
 * механики намерение жило только до конца момента. Здесь оно персистится:
 * тулза #come_back_later записывает вкладку, а LifeLoop через reminders
 * возвращает её ей, когда время пришло. Код не решает, возвращаться ли, —
 * только напоминает, что она сама об этом попросила.
 */
public final class DeferredTabs {

    private static final Logger log = LoggerFactory.getLogger(DeferredTabs.class);

    /** Минимум: «пара минут» короче не имеет смысла — момент не кончился бы. */
    public static final long MIN_DELAY_MINUTES = 5;
    /** Максимум: дольше это уже не «вернусь к вкладке», а «когда-нибудь». */
    public static final long MAX_DELAY_MINUTES = 120;

    public record Tab(String url, String title, Instant dueAt) {}

    private final Path file;
    private final List<Tab> tabs = new ArrayList<>();

    /**
     * Часы: срок созревания проверяется тестами без ожидания минут.
     * Как у DeferredReplies и PendingReplies — иначе «созрело» проверить
     * можно только реальным ожиданием, и такие проверки в тестах не пишут.
     */
    private final java.time.Clock clock;

    public DeferredTabs(Path file) {
        this(file, java.time.Clock.systemUTC());
    }

    DeferredTabs(Path file, java.time.Clock clock) {
        this.file = file;
        this.clock = clock;
        load();
    }

    /**
     * Отложить вкладку на N минут.
     * @return сколько минут реально установлено (после clamp — для ответа модели)
     */
    public synchronized long defer(String url, String title, long minutes) {
        long clamped = Math.clamp(minutes, MIN_DELAY_MINUTES, MAX_DELAY_MINUTES);
        // модель может прислать переносы: они ломали формат файла (одна запись = строка)
        String cleanUrl = clean(url);
        String cleanTitle = clean(title);
        tabs.removeIf(tab -> tab.url().equals(cleanUrl));
        tabs.add(new Tab(cleanUrl, cleanTitle, clock.instant().plusSeconds(clamped * 60)));
        persist();
        return clamped;
    }

    /** Переводы строк ломают построчный формат файла: чистим до сохранения. */
    private static String clean(String value) {
        return value == null ? "" : value.replaceAll("[\\r\\n\\t]+", " ").strip();
    }

    /** Созревшие вкладки: пора напомнить. Несозревшие остаются ждать. */
    public synchronized List<Tab> due() {
        Instant now = clock.instant();
        List<Tab> ripe = tabs.stream().filter(tab -> !tab.dueAt().isAfter(now)).toList();
        if (!ripe.isEmpty()) {
            tabs.removeAll(List.copyOf(ripe));
            persist();
        }
        return ripe;
    }

    /** До ближайшего созревания; MAX_VALUE, если ничего не отложено.
     *  Просроченное даёт ноль — и сокращает паузу до пробуждения:
     *  вкладка, время которой вышло посреди сессии, не должна ждать
     *  полного wait, как DeferredReplies. */
    public synchronized long millisUntilNext() {
        long now = clock.millis();
        return tabs.stream()
                // нижняя граница: просроченное даёт 0, а не отрицательное
                // значение (любой вызывающий, передавший его в sleep, упал бы)
                .mapToLong(tab -> Math.max(0, tab.dueAt().toEpochMilli() - now))
                .min()
                .orElse(Long.MAX_VALUE);
    }

    public synchronized int size() {
        return tabs.size();
    }

    private void persist() {
        if (file == null) {
            return; // без файла — только в памяти (тесты, пробы)
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            List<String> lines = new ArrayList<>();
            for (Tab tab : tabs) {
                lines.add(tab.dueAt().toEpochMilli() + "\t" + tab.url() + "\t" + tab.title());
            }
            // Уникальный tmp + fsync внутри AtomicFiles: фиксированное имя
            // «*.tmp» при двух писателях теряло бы файл между write и move.
            AtomicFiles.writeString(file, String.join("\n", lines) + (lines.isEmpty() ? "" : "\n"));
        } catch (IOException e) {
            // намерения не персистятся — не повод ронять момент
            log.warn("Не удалось сохранить отложенные вкладки: {}", e.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\t", 3);
                if (parts.length < 2) continue;
                try {
                    Instant due = Instant.ofEpochMilli(Long.parseLong(parts[0]));
                    String title = parts.length > 2 ? parts[2] : "";
                    tabs.add(new Tab(parts[1], title, due));
                } catch (NumberFormatException | java.time.DateTimeException ignored) {
                    // битая строка — теряем только её. DateTimeException тоже
                    // ловим: Instant.ofEpochMilli на огромном числе бросает
                    // его, и порченый файл не давал приложению запуститься
                }
            }
        } catch (IOException e) {
            log.warn("Отложенные вкладки не прочитались: {}", e.getMessage());
        }
    }
}
