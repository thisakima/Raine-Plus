package ru.rainedev.raine.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Несколько ключей модели в одной настройке: порядок, повторы, пустота. */
class LlmKeysTest {

    @Test
    void severalKeysAreSplitInOrderWithoutDuplicates() {
        var llm = new Config.Llm("http://example.invalid", "model",
                " first-key , second-key;first-key\nthird-key ", 0.2);

        assertEquals(List.of("first-key", "second-key", "third-key"), llm.apiKeys());
    }

    @Test
    void singleKeyStaysSingle() {
        var llm = new Config.Llm("http://example.invalid", "model", "only-key", 0.2);

        assertEquals(List.of("only-key"), llm.apiKeys());
    }

    @Test
    void emptyListIsAStartupError() {
        // «,; » проходит require (строка не пустая), но ключей в ней нет:
        // молча стартовать с пустым Bearer — значит уронить каждый запрос
        assertThrows(IllegalArgumentException.class,
                () -> new Config.Llm("http://example.invalid", "model", " , ; ", 0.2).apiKeys());
    }

    @Test
    void blankKeyMeansNoAuth() {
        // пустой ключ у локального сервера — «без авторизации», как у эмбеддингов
        assertEquals(List.of(""), new Config.Llm("http://127.0.0.1:11434/v1", "model", "", 0.2).apiKeys());
    }

    @Test
    void blankEmbeddingKeyMeansNoAuth() {
        // пустой ключ у локального сервера — это «без авторизации», а не ошибка
        assertEquals(List.of(""), new Config.Embedding("http://127.0.0.1:11434/v1", "", "model").apiKeys());
        assertEquals(List.of("a", "b"),
                new Config.Embedding("http://example.invalid", "a,b", "model").apiKeys());
    }
}
