package ru.rainedev.raine.llm;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** Клиент к языковой модели. Отдельный интерфейс — чтобы в тестах подменять заглушкой. */
public interface LlmClient {

    /**
     * @param systemPrompt системный промпт целиком
     * @param history      диалог; последним обычно идёт уведомление
     * @param tools        описания инструментов в формате OpenAI, может быть пустым
     */
    ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools);

    /** Имя модели, которую использует клиент (для статистики). */
    String modelName();

    /** Вектор для поиска по дневнику. */
    double[] embedding(String input);

    /**
     * Токены, потраченные на эмбеддинги со времени последнего вызова.
     * Нужно ночной консолидации: её лимит — ответы И эмбеддинги, а вектор
     * приходит без usage, и без этого счётчика эмбеддинги были бесплатны.
     * Дефолт 0 — клиенты без подсчёта.
     */
    default long drainEmbeddingTokens() {
        return 0;
    }

    /**
     * Описывает картинку словами.
     *
     * @param model какой моделью смотреть — дешёвой или основной
     */
    default String describeImage(String model, String systemPrompt, String context, byte[] image) {
        throw new UnsupportedOperationException("Зрение не подключено");
    }
}
