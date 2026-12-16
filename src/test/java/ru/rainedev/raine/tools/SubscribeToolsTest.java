package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * Инструменты подписки: она сама решает, на кого подписаться,
 * как человек — увидела интересного автора и пошла искать.
 */
class SubscribeToolsTest {

    @Test
    void findChatExistsInTools() throws Exception {
        // проверяем, что инструмент существует и правильно описан
        String content = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("src/main/java/ru/rainedev/raine/tools/TelegramTools.java")), "UTF-8");
        assertTrue(content.contains("find_chat"), "инструмент find_chat должен существовать");
        assertTrue(content.contains("@username"), "должен принимать юзернейм");
    }

    @Test
    void joinChatExistsInTools() throws Exception {
        String content = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("src/main/java/ru/rainedev/raine/tools/TelegramTools.java")), "UTF-8");
        assertTrue(content.contains("join_chat"), "инструмент join_chat должен существовать");
        assertTrue(content.contains("chat_id"), "должен принимать chat_id");
        assertTrue(content.contains("link"), "должен принимать ссылку из bio");
        assertTrue(content.contains("your call") || content.contains("It's your call"),
                "должно быть сказано, что это её решение");
    }

    @Test
    void subscriptionToolsAreInTheTelegramReference() throws Exception {
        var root = java.nio.file.Path.of("prompts-example");
        String system = java.nio.file.Files.readString(root.resolve("system.md"));
        String character = java.nio.file.Files.readString(root.resolve("character_base.md"));
        String reference = system.substring(system.indexOf("<tool_reference>"));
        assertTrue(reference.contains("#find_chat"));
        assertTrue(reference.contains("#join_chat"));
        assertFalse(character.contains("#find_chat"), "биография также используется без инструментов");
        assertFalse(character.contains("#join_chat"));
    }
}
