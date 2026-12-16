package ru.rainedev.raine.memory;

import java.util.List;

/** Разбор того, что модель вернула текстом. */
public final class ModelText {

    /**
     * Признаки того, что модель написала вызов инструмента текстом вместо
     * настоящего вызова. Такое нельзя сохранять: разметка осядет в памяти
     * и будет всплывать вперемешку с воспоминаниями.
     */
    private static final List<String> TOOL_CALL_MARKUP =
            List.of("dsml", "tool_calls", "<invoke ", "</invoke>", "<function=", "<tool_call>", "</tool_call>", "<｜");

    private ModelText() {}

    /** Служебный отказ провайдера не должен стать единственной записью вместо исходной памяти. */
    static boolean invalidMemoryReply(ru.rainedev.raine.llm.ChatResponse response) {
        if (response.filtered() || !response.toolCalls().isEmpty()) return true;
        String text = response.text().strip().toLowerCase(java.util.Locale.ROOT);
        return text.startsWith("the prompt could not be submitted")
                || text.startsWith("your prompt could not be submitted")
                || text.startsWith("the prompt contains sensitive words")
                || text.startsWith("content policy violation")
                || text.matches("(?s)^(?:(?:i['’]m )?sorry[,!. ]+)?i (?:can['’]t|cannot) assist with that\\b.*");
    }

    public static boolean looksLikeToolCall(String content) {
        if (content == null) return false;
        String lower = content.toLowerCase(java.util.Locale.ROOT);
        return TOOL_CALL_MARKUP.stream().anyMatch(lower::contains);
    }

    /** Снимает обёртки, которые модель дописывает по своей инициативе. */
    public static String unwrap(String content, String... tags) {
        if (content == null) {
            return "";
        }
        String result = content.replaceAll("```[a-z]*", "");
        for (String tag : tags) {
            // тег может прийти с довеском: модели любят вписывать в него свою
            // служебную разметку, и тогда простая замена его не узнаёт
            result = result.replaceAll("</?[^<>]*" + java.util.regex.Pattern.quote(tag) + "[^<>]*>", "");
        }
        return result.strip();
    }
}
