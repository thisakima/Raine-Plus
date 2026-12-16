package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Разбор аргументов, которые модель присылает как придётся.
 * <p>
 * Именно здесь ошибка стоит дороже всего: неверно прочитанное число уходит
 * в Telegram как настоящее действие (сообщение не тому, бан не того), а
 * неверно разобранный список — как частично выполненная пачка.
 */
class ToolArgumentParsingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void pollDraftRejectsMalformedOptionsInsteadOfSilentlyDroppingThem() {
        // опрос создаётся сразу и для всех: молча потерянный вариант — это
        // опрос, в котором нельзя проголосовать за то, что обсуждали
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollDraft(json("{\"question\":\"Что?\",\"options\":\"да, нет\"}")));
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollDraft(json("{\"options\":[\"да\",\"нет\"]}")));
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollDraft(json("{\"question\":\"Что?\",\"options\":[\"да\",1]}")));
        // одна опция — не опрос
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollDraft(json("{\"question\":\"Что?\",\"options\":[\"да\"]}")));
        // повторы вариантов бессмысленны
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollDraft(json("{\"question\":\"Что?\",\"options\":[\"да\",\"да\"]}")));
        // пустая строка вопроса
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollDraft(json("{\"question\":\"  \",\"options\":[\"да\",\"нет\"]}")));
    }

    @Test
    void pollDraftReadsFlagsOnlyAsRealBooleans() {
        var draft = TelegramTools.pollDraft(json(
                "{\"question\":\"Что?\",\"options\":[\"да\",\"нет\"],\"anonymous\":false,"
                        + "\"multiple_answers\":true,\"allow_revoting\":false}"));
        assertEquals(false, draft.anonymous());
        assertEquals(true, draft.multiple());
        assertEquals(false, draft.revoting());
        // строка «maybe» вместо булева — не повод тихо выбрать значение по умолчанию
        assertThrows(IllegalArgumentException.class, () -> TelegramTools.pollDraft(json(
                "{\"question\":\"Что?\",\"options\":[\"да\",\"нет\"],\"anonymous\":\"maybe\"}")));
    }

    @Test
    void pollSelectionRefusesLabelsAndNegativeIds() {
        // голос — это индексы, а не подписи: «чай» вместо 2 отправил бы чужой голос
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollSelection(json("{\"option_ids\":[\"чай\"]}")));
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollSelection(json("{\"option_ids\":[-1]}")));
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollSelection(json("{\"option_ids\":[1.5]}")));
        assertThrows(IllegalArgumentException.class,
                () -> TelegramTools.pollSelection(json("{\"option_ids\":2}")));
        assertEquals(List.of(0, 2), TelegramTools.pollSelection(json("{\"option_ids\":[0,2]}")));
        assertEquals(List.of(), TelegramTools.pollSelection(json("{\"option_ids\":[]}")));
    }

    @Test
    void userAndChatIdListsSkipGarbageInsteadOfFailingTheWholeBatch() {
        // список участников/чатов приходит из текста модели: мусор в нём —
        // не повод не позвать остальных
        ObjectNode args = JsonNodeFactory.instance.objectNode();
        args.put("user_ids", "123, 456 ,, мусор, 789");
        assertEquals(3, idsOf(args, "user_ids").length);

        args.put("user_ids", "");
        assertEquals(0, idsOf(args, "user_ids").length);
        // ноль — не идентификатор: он означал бы «самого себя» в некоторых запросах
        args.put("user_ids", "0, 5");
        assertEquals(1, idsOf(args, "user_ids").length);
    }

    @Test
    void coordinatesAreReadFromTextWithEitherSeparator() {
        // модель присылает то числом, то строкой с запятой вместо точки
        assertEquals(55.75, doubleOf(json("{\"latitude\":55.75}"), "latitude"), 1e-9);
        assertEquals(55.75, doubleOf(json("{\"latitude\":\"55,75\"}"), "latitude"), 1e-9);
        assertEquals(-37.62, doubleOf(json("{\"latitude\":\" -37.62 \"}"), "latitude"), 1e-9);
        // нечисловое — не превращается в 0: ноль это точка в Гвинейском заливе
        assertTrue(Double.isNaN(doubleOf(json("{\"latitude\":\"55.75O\"}"), "latitude", Double.NaN)));
        assertEquals(7, doubleOf(json("{}"), "latitude", 7), 1e-9);
    }

    @Test
    void windowSizeIsBoundedInBothDirections() {
        assertEquals(10, window(json("{}"), "before"), "по умолчанию — стандартное окно");
        assertEquals(0, window(json("{\"before\":-5}"), "before"));
        assertEquals(25, window(json("{\"before\":9999}"), "before"));
        assertEquals(3, window(json("{\"before\":\"3\"}"), "before"));
    }

    /** id-список: доступен только через приватный хелпер, поэтому через отражение. */
    private static long[] idsOf(ObjectNode args, String field) {
        try {
            var method = TelegramTools.class.getDeclaredMethod("parseUserIds", String.class);
            method.setAccessible(true);
            return (long[]) method.invoke(null, args.path(field).asText(""));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static double doubleOf(JsonNode args, String name) {
        return doubleOf(args, name, Double.NaN);
    }

    private static double doubleOf(JsonNode args, String name, double fallback) {
        try {
            var method = TelegramTools.class.getDeclaredMethod("doubleOf", JsonNode.class, String.class, double.class);
            method.setAccessible(true);
            return (double) method.invoke(null, args, name, fallback);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int window(JsonNode args, String name) {
        try {
            var method = TelegramTools.class.getDeclaredMethod("window", JsonNode.class, String.class);
            method.setAccessible(true);
            return (int) method.invoke(null, args, name);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void badIndexNeverClosesTheCurrentTab() {
        assertEquals(-1, TelegramTools.tabIndex(json("{}"), true));
        assertEquals(0, TelegramTools.tabIndex(json("{\"index\":0}"), true));
        assertThrows(IllegalArgumentException.class, () -> TelegramTools.tabIndex(json("{}"), false));
        for (String index : List.of("-1", "null", "1.5", "4294967296")) {
            var args = json("{\"index\":" + index + "}");
            assertThrows(IllegalArgumentException.class, () -> TelegramTools.tabIndex(args, true));
        }
    }

    @Test
    void oversizedArgumentsCannotWrapToAnotherTopicStoryOrInviteLimit() {
        var tools = new TelegramTools(null, null, null, null, null);
        var args = JsonNodeFactory.instance.objectNode().put("topic_id", 4294967297L)
                .put("name", "test").put("story_id", "4294967297").put("privacy", "contacts")
                .put("member_limit", 4294967296L).put("latitude", "55").put("longitude", "37")
                .put("live_period", 4294967296L);
        for (var tool : List.of(tools.editForumTopic(1), tools.deleteForumTopic(1),
                tools.toggleForumTopicPinned(1), tools.toggleForumTopicClosed(1),
                tools.setStoryPrivacy(1), tools.createChatInviteLink(1), tools.sendLocation(1))) {
            assertThrows(IllegalArgumentException.class, () -> tool.call(args), tool.name());
        }
    }

    @Test
    void negativeLivePeriodDoesNotSendAStaticLocation() {
        var tools = new TelegramTools(null, null, null, null, null);
        var args = json("{\"latitude\":55,\"longitude\":37,\"live_period\":-1}");
        assertTrue(tools.sendLocation(1).call(args).contains("Live locations"));
    }
}
