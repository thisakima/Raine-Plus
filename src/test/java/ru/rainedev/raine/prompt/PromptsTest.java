package ru.rainedev.raine.prompt;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;

class PromptsTest {

    private static final Config.Character CHARACTER = new Config.Character("Raine", "", "@raine_tyan", "");

    @Test
    void emptyVoiceUsesBundledTextUntilNextEdit(@TempDir Path dir) throws IOException {
        var prompts = new Prompts(dir, CHARACTER);
        var voice = dir.resolve("messages_epilogue.md");
        String header = "---\r\nОписание\r\n---";
        Files.writeString(voice, header);
        assertTrue(prompts.conversation().contains("Строго соблюдаю эти правила"));
        assertTrue(Files.readString(voice).equals(header));
        Files.writeString(voice, "Новый текст");
        assertTrue(prompts.conversation().contains("Новый текст"));
    }

    @Test
    void ageAndDateFollowConfiguration(@TempDir Path dir) {
        var birth = java.time.LocalDate.now().minusYears(23);
        var configured = new Config.Character("Raine", "", "@raine", birth.toString());
        String profile = new Prompts(dir, configured).load("character_base.md");
        assertTrue(profile.contains("I'm 23,"));
        assertTrue(profile.contains("I was born on " + birth));
        String undated = new Prompts(dir, CHARACTER).load("character_base.md");
        assertTrue(undated.contains("I'm 19,"));
        assertFalse(undated.contains("I was born on"));
    }

    @Test
    void substitutesPlaceholders(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("a.md"), "Тебя зовут ${CHARACTER_NAME} (${CHARACTER_NICKNAME}).");

        String result = new Prompts(dir, CHARACTER).load("a.md");

        assertTrue(result.contains("Тебя зовут Raine (@raine_tyan)."));
    }

    @Test
    void stripsHumanReadableHeader(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("a.md"), """
                ---
                Комментарий для человека, модели он не нужен.
                ---

                Полезный текст.""");

        String result = new Prompts(dir, CHARACTER).load("a.md");

        assertFalse(result.contains("Комментарий для человека"));
        assertTrue(result.startsWith("Полезный текст."));
    }

    @Test
    void bomBeforeHeaderDoesNotHideIt(@TempDir Path dir) throws IOException {
        // файл, сохранённый редактором с BOM: заголовок всё равно обязан срезаться
        Files.writeString(dir.resolve("a.md"),
                "\uFEFF---\nКомментарий для человека.\n---\n\nПолезный текст.");

        String result = new Prompts(dir, CHARACTER).load("a.md");

        assertFalse(result.contains("Комментарий для человека"));
        assertTrue(result.startsWith("Полезный текст."));
    }

    @Test
    void failsLoudlyOnUnknownPlaceholder(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("a.md"), "Привет, ${SOMETHING_ELSE}!");

        Prompts prompts = new Prompts(dir, CHARACTER);

        // молча оставить ${...} в промпте опаснее, чем упасть: модель увидит мусор
        assertThrows(IllegalStateException.class, () -> prompts.load("a.md"));
    }

    @Test
    void missingPromptIsLaidOutFromTheBuild(@TempDir Path dir) {
        // иначе бот не запустится, пока рядом не окажется всех файлов
        String loaded = new Prompts(dir, CHARACTER).load("diary_save.md");

        assertFalse(loaded.isBlank());
        assertTrue(Files.exists(dir.resolve("diary_save.md")), "промпт должен лечь рядом");
    }

    @Test
    void editedPromptIsPickedUpWithoutRestart(@TempDir Path dir) throws IOException {
        Prompts prompts = new Prompts(dir, CHARACTER);
        Files.writeString(dir.resolve("a.md"), "первая редакция");
        assertTrue(prompts.load("a.md").contains("первая"));

        Files.writeString(dir.resolve("a.md"), "вторая редакция");

        assertTrue(prompts.load("a.md").contains("вторая"), "правка должна подхватываться на ходу");
    }

    @Test
    void lazyPromptIsReadAtTheMomentItIsNeeded(@TempDir Path dir) throws IOException {
        Prompts prompts = new Prompts(dir, CHARACTER);
        Files.writeString(dir.resolve("a.md"), "первая редакция");
        var lazy = prompts.lazy("a.md");

        Files.writeString(dir.resolve("a.md"), "вторая редакция");

        assertTrue(lazy.get().contains("вторая"));
    }

    @Test
    void conversationIncludesTheBundledVoiceForTextAndTelegramTools(@TempDir Path dir) {
        Prompts prompts = new Prompts(dir, CHARACTER);
        String conversation = prompts.conversation();

        assertTrue(conversation.contains("<conversation_voice>\n" + prompts.load("messages_epilogue.md")));
        assertTrue(conversation.contains("<telegram_text_only>"));
        assertTrue(conversation.contains("Строго соблюдаю эти правила"));
        assertTrue(conversation.contains("Длинное сообщение пишу только"));
        assertTrue(conversation.contains("без деталей потеряется смысл"));
        assertTrue(conversation.contains("без длинных тире, кавычек"));
        assertFalse(conversation.contains("80 знаков"));
        assertFalse(conversation.contains("14 слов"));
        assertFalse(conversation.contains("#send_protected_message"));
        assertTrue(conversation.contains("<telegram_tools_only>"));
        assertTrue(conversation.indexOf("<conversation_voice>") < conversation.indexOf("<tool_reference>"));
        assertFalse(conversation.contains("${CHARACTER_NAME}"));
    }

    @Test
    void assemblesRealSystemPrompt(@TempDir Path dir) {
        Prompts prompts = new Prompts(dir, CHARACTER);

        String system = prompts.system("");

        assertFalse(system.contains("${"), "в собранном промпте не должно остаться плейсхолдеров");
        assertTrue(system.contains("Raine"));
        assertTrue(system.length() > 10_000, "системный промпт подозрительно короткий");
    }
}
