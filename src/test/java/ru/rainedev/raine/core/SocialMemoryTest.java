package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Память лент: то, что она видела в соцсетях, переживает момент —
 * без неё долгая сессия терялась бы в амнезии при сбросе контекста.
 */
class SocialMemoryTest {

    @TempDir
    Path dir;

    @Test
    void socialPagesAreRemembered() {
        SocialMemory memory = new SocialMemory(null);
        memory.observe("https://www.tiktok.com/@someone/video/123",
                "Рецепт пасты за 5 минут\nкуча комментариев\n#еда");
        String prompt = memory.asPrompt();
        assertTrue(prompt.contains("tiktok.com"), prompt);
        assertTrue(prompt.contains("Рецепт пасты"), prompt);
        assertFalse(prompt.contains("\nкуча"), "факт — одна строка, не пересказ");
    }

    @Test
    void anySiteIsRememberedUniversally() {
        // она человек: помнит и вики, и форум, и соцсеть — без списков сайтов
        SocialMemory memory = new SocialMemory(null);
        memory.observe("https://en.wikipedia.org/wiki/Coffee", "Coffee is a drink");
        memory.observe("https://forum.example.ru/threads/123", "кто-то объяснил то же самое");
        memory.observe("https://www.tiktok.com/@someone/video/1", "кот танцует");

        String prompt = memory.asPrompt();
        assertTrue(prompt.contains("en.wikipedia.org"), prompt);
        assertTrue(prompt.contains("forum.example.ru"), prompt);
        assertTrue(prompt.contains("tiktok.com"), prompt);
        assertTrue(prompt.contains("Coffee is a drink"), prompt);
        assertTrue(prompt.contains("кот танцует"), prompt);
    }

    @Test
    void chromePagesAndBlankAreNotMemory() {
        SocialMemory memory = new SocialMemory(null);
        memory.observe("about:blank", "ничего");
        memory.observe("", "ничего");
        memory.observe(null, "ничего");
        memory.observe("https://vk.com/feed", "");
        memory.observe("https://vk.com/feed", null);
        assertEquals("", memory.asPrompt(), "пустота и служебные страницы не память");
    }

    @Test
    void repeatsAreNotRecorded() {
        SocialMemory memory = new SocialMemory(null);
        memory.observe("https://vk.com/feed", "Новая запись в группе");
        memory.observe("https://vk.com/feed", "Новая запись в группе");
        memory.observe("https://vk.com/feed", "Новая запись в группе");
        String prompt = memory.asPrompt();
        assertEquals(1, prompt.split("\n- ").length - 1, "один факт, не три");
    }

    @Test
    void factsAreBoundedAndOldestDropOut() {
        SocialMemory memory = new SocialMemory(null);
        for (int i = 0; i < 40; i++) {
            memory.observe("https://www.tiktok.com/video/" + i, "видео номер " + i);
        }
        String prompt = memory.asPrompt();
        assertTrue(prompt.contains("видео номер 39"), "свежее живо");
        assertFalse(prompt.contains("видео номер 0"), "самое старое вытиснилось");
    }

    @Test
    void longTextIsTruncatedWithoutBreakingEmoji() {
        SocialMemory memory = new SocialMemory(null);
        memory.observe("https://vk.com/feed", "детали".repeat(100) + "🎬");
        String prompt = memory.asPrompt();
        // сам факт обрезан (заголовок блока ~100 символов + факт ≤161+…)
        assertTrue(prompt.length() < 400, "факт короткий: " + prompt.length());
        String fact = factOf(prompt);
        assertTrue(fact.endsWith("…"), "длинный факт обрезан: " + fact);
        assertFalse(hasUnpairedSurrogate(prompt), "ни одного полусуррогата: " + fact);
    }

    /** Эмодзи ровно на границе обрезки: уходит целиком или не уходит вовсе. */
    @Test
    void emojiOnTheCutBoundaryIsNeverSplit() {
        String emoji = new String(Character.toChars(0x1F3AC));
        // «vk.com: » — 8 символов, предел факта — 160: ещё 151 буква, и старший
        // суррогат эмодзи встаёт ровно в последний оставляемый символ
        SocialMemory cut = new SocialMemory(null);
        cut.observe("https://vk.com/feed", "д".repeat(151) + emoji + "хвост".repeat(60));
        String cutFact = factOf(cut.asPrompt());
        assertTrue(cutFact.endsWith("…"), "длинный факт обрезан: " + cutFact);
        assertFalse(cutFact.contains(emoji), "не влез — отброшен целиком: " + cutFact);
        assertFalse(hasUnpairedSurrogate(cutFact), "полусуррогата нет: " + cutFact);

        // на символ короче — влезает целиком и остаётся целым
        SocialMemory kept = new SocialMemory(null);
        kept.observe("https://vk.com/feed", "д".repeat(150) + emoji);
        String keptFact = factOf(kept.asPrompt());
        assertTrue(keptFact.endsWith(emoji), "влез целиком: " + keptFact);
        assertFalse(hasUnpairedSurrogate(keptFact), "полусуррогата нет: " + keptFact);
    }

    /** Сам факт из блока: строка, начинающаяся с маркера списка. */
    private static String factOf(String prompt) {
        return prompt.lines().filter(line -> line.startsWith("- ")).findFirst().orElseThrow();
    }

    /** Высокий суррогат без низкого после него или низний без высокого перед ним. */
    private static boolean hasUnpairedSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) return true;
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void survivesRestart(@TempDir Path dir2) throws Exception {
        Path file = dir2.resolve("social_feed.txt");
        SocialMemory first = new SocialMemory(file);
        first.observe("https://www.tiktok.com/video/1", "кот танцует");
        first.observe("https://vk.com/feed", "мем про понедельник");

        SocialMemory second = new SocialMemory(file);
        String prompt = second.asPrompt();
        assertTrue(prompt.contains("кот танцует"), "след лент переживает рестарт");
        assertTrue(prompt.contains("мем про понедельник"));
    }
}
