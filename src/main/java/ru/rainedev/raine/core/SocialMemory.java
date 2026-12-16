package ru.rainedev.raine.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Что она видела в лентах — честная память о контенте.
 * <p>
 * Долгая соц-сессия упирается в бюджет контекста: скриншот стоит ~1300
 * токенов, и через пару десятков взглядов момент сбрасывается, теряя
 * «что я уже видела». Здесь живёт лёгкий след: факт увиденного в ленте
 * TikTok/ВК/YouTube одной строкой. Память нужна ей не как отчёт, а как
 * материал: «то видео, что вчера понравилось», «вернуться к посту».
 * Пишется только при чтении страниц соцсетей, читается в контекст момента.
 */
public final class SocialMemory {

    private static final Logger log = LoggerFactory.getLogger(SocialMemory.class);

    /** Сколько последних фактов держим: чуть больше, чем приходит за день. */
    static final int MAX_FACTS = 30;

    /** Один факт — короткая строка, не пересказ. */
    static final int MAX_FACT_CHARS = 160;

    private final ArrayDeque<String> facts = new ArrayDeque<>();
    private final Path file;

    public SocialMemory(Path file) {
        this.file = file;
        load();
    }

    /**
     * Запомнить факт увиденного — с любой страницы, а не только из соцсетей:
     * человек помнит и статью из вики, и форум, и магазин, где всё смотрел.
     * @param url адрес страницы (даёт метку сайта в факте)
     * @param excerpt кусок текста страницы, из которого выжата одна строка
     */
    public void observe(String url, String excerpt) {
        if (url == null || url.isBlank() || url.startsWith("about:") || excerpt == null || excerpt.isBlank()) {
            return;
        }
        // много вкладок: URL может быть чужой для текста — метка бы соврала,
        // и неверный факт остался бы в файле. Ждём честного URL.
        if (!urlIsHostVerified(url)) {
            return;
        }
        String fact = siteName(url) + ": " + squeeze(excerpt);
        if (fact.length() > MAX_FACT_CHARS) {
            int cut = MAX_FACT_CHARS;
            if (Character.isHighSurrogate(fact.charAt(cut - 1))) {
                cut--;
            }
            fact = fact.substring(0, cut) + "…";
        }
        // DreamJournal ночью читает след с потока сна (может быть поток панели),
        // пока цикл пишет — без лока ArrayDeque рвался бы CME
        synchronized (facts) {
            // повтор подряд не пишем: одна и та же страница в нескольких read
            if (!facts.isEmpty() && facts.getLast().equals(fact)) {
                return;
            }
            facts.addLast(fact);
            while (facts.size() > MAX_FACTS) {
                facts.removeFirst();
            }
        }
        persist();
    }

    /** Материал для контекста момента; пусто — если смотреть не приходилось. */
    public String asPrompt() {
        List<String> snapshot;
        synchronized (facts) {
            if (facts.isEmpty()) {
                return "";
            }
            snapshot = List.copyOf(facts);
        }
        return "Things you saw recently online, wherever you were (just what you came across — "
                + "not a task list):\n- " + String.join("\n- ", snapshot);
    }

    /** Метка сайта: домен из URL — универсально, без списков. */
    static String siteName(String url) {
        java.util.regex.Matcher host = HOST_PATTERN.matcher(url);
        if (!host.find()) {
            return "page";
        }
        String name = host.group(1).toLowerCase(java.util.Locale.ROOT);
        if (name.startsWith("www.")) {
            name = name.substring(4);
        }
        return name;
    }

    /** У URL есть честный host: при нескольких вкладках текст другой вкладки
     *  был бы записан с чужой меткой — такие страницы не запоминаем. */
    private static boolean urlIsHostVerified(String url) {
        return HOST_PATTERN.matcher(url).find();
    }

    private static final java.util.regex.Pattern HOST_PATTERN =
            java.util.regex.Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#]+)");

    /** Только URL с хостом: страница, которую честно можно атрибутировать.
     *  Паттерн уже скомпилирован выше (HOST_PATTERN с якорем ^ в начале):
     *  find() с ^ означает «схема://хост в самом начале строки», поэтому
     *  «javascript:…» без // не пройдёт, а обычный URL с путём — пройдёт.
     *  Раньше здесь компилировался свой Pattern на каждый вызов. */
    static boolean hasHost(String url) {
        return url != null && urlIsHostVerified(url);
    }

    /** Текст страницы в одну строку: переносы и столбцы разрывали бы факт. */
    private static String squeeze(String excerpt) {
        return excerpt.replaceAll("\\s+", " ").strip();
    }

    private void persist() {
        if (file == null) {
            return;
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            // снимок под локом: writer итерирует коллекцию, а observe
            // в это время может её менять
            List<String> snapshot;
            synchronized (facts) {
                snapshot = List.copyOf(facts);
            }
            // AtomicFiles сам делает уникальный временный файл: фиксированный
            // «*.tmp» ломался бы при двух одновременных persist()
            String content = snapshot.isEmpty() ? "" : String.join("\n", snapshot) + "\n";
            ru.rainedev.raine.storage.AtomicFiles.writeString(file, content);
        } catch (IOException e) {
            // след лент не стоит хода
            log.debug("Соц-память не сохранилась: {}", e.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (!line.isBlank()) {
                    facts.addLast(line.strip());
                }
            }
            while (facts.size() > MAX_FACTS) {
                facts.removeFirst();
            }
        } catch (IOException e) {
            log.debug("Соц-память не прочиталась: {}", e.getMessage());
        }
    }
}
