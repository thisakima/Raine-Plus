package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import it.tdlight.jni.TdApi;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.core.LowQualityException;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.ToolCall;
import ru.rainedev.raine.phone.ChatScreen;
import ru.rainedev.raine.phone.MessageFormatter;
import ru.rainedev.raine.tools.TelegramTools;

/**
 * Отметка о прочтении при открытии чата.
 * <p>
 * TDLib откладывает отправку подтверждения на 3 секунды, пока чат открыт
 * (MIN_READ_HISTORY_DELAY в MessagesManager): собеседник всё это время видит
 * сообщения непрочитанными. Поэтому читать надо ДО открытия чата — на закрытом
 * чате подтверждение уходит сразу.
 */
class ReadReceiptsTest {
    private static final long CHAT_ID = 42;
    private static final long SELF_ID = 7;
    private static final long FIRST = 1L << 20;
    private static final long SECOND = 2L << 20;
    private static final long LATEST = 3L << 20;

    private static ToolCall call(String name, String args) {
        return new ToolCall(name, "function", new ToolCall.Function(name, args));
    }

    @Test void rejectedSwitchCannotLeaveTheOldRecipientActive() {
        var open = call("open_chat_by_id", "{\"chat_id\":42}");
        var send = call("send_telegram_message", "{\"text\":\"привет\",\"typos\":0}");
        var other = call("open_chat_by_id", "{\"chat_id\":51}");
        for (var batch : List.of(List.of(call("open_chat_by_id", "{}"), send),
                List.of(call("open_chat_by_id", "{"), send),
                List.of(call("open_chat_by_id", "{\"chat_id\":1.5}"), send),
                List.of(open, other, send))) {
            var fake = new FakeTdlib(null);
            var box = new Toolbox(fake.tools(false).openById());
            box.invoke(List.of(open));
            assertTrue(box.names().contains(send.name()));
            var result = box.invoke(batch);
            assertFalse(fake.requests.stream().anyMatch(TdApi.SendMessage.class::isInstance), result.toString());
            assertFalse(box.names().contains(send.name()));
        }
    }

    @Test void liveLocationRequiresAnAlreadyOpenWritableChat() {
        var fake = new FakeTdlib(null);
        var tools = fake.tools(false);
        var box = new Toolbox(tools.openById());
        tools.addAllChatTools(0, tool -> box.add(tool.inScope(() -> false)));
        String schema = box.asJson().toString();
        assertTrue(schema.contains("send_live_location"));
        assertFalse(box.names().contains("send_live_location"));
        var open = call("open_chat_by_id", "{\"chat_id\":42}");
        var share = call("send_live_location", "{\"latitude\":10,\"longitude\":20}");
        var result = box.invoke(List.of(open, share));
        assertTrue(result.getLast().content().contains("недоступен"));
        assertTrue(box.names().contains("send_live_location"));
        assertTrue(box.names().contains("stop_live_location"));
        tools.closeOpened();
        assertFalse(box.names().contains("send_live_location"));
        assertFalse(box.names().contains("stop_live_location"));
        assertFalse(fake.requests.stream().anyMatch(TdApi.SendMessage.class::isInstance));
    }

    @Test
    void redeliveryAndOldHistoryCannotCancelANewerReminder(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var incoming = message(SECOND, false, "new");
        var tools = new FakeTdlib(incoming).tools(false);
        var reminders = new ru.rainedev.raine.memory.DeferredReplies(dir.resolve("reminders"));
        tools.deferredReplies(reminders);
        tools.observeIncoming(incoming);
        reminders.defer(CHAT_ID, "title", "later", 60000);
        tools.observeIncoming(incoming);
        tools.observeIncoming(message(FIRST, false, "older"));
        assertTrue(reminders.millisUntilNext(0) < Long.MAX_VALUE);
        tools.observeIncoming(message(LATEST, false, "next"));
        assertEquals(Long.MAX_VALUE, reminders.millisUntilNext(0));
    }

    @Test
    void readReceiptGoesOutBeforeTheChatIsOpened() {
        var tdlib = new FakeTdlib(message(LATEST, false, "newest"),
                message(SECOND, false, "second"), message(FIRST, false, "first"));
        var tools = tdlib.tools(false);

        String result = tools.openById().handler().call(
                JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID), ignored -> {});

        assertTrue(result.contains("newest"), result);
        assertEquals(LATEST, tdlib.readThrough, "отметка должна дойти до последнего сообщения");
        assertFalse(tdlib.receipts().isEmpty(), "подтверждение о прочтении должно уйти");

        int view = tdlib.first(TdApi.ViewMessages.class);
        int open = tdlib.first(TdApi.OpenChat.class);
        assertTrue(view < open,
                "ViewMessages обязан идти ДО OpenChat, иначе TDLib отложит его на 3 секунды");
    }

    @Test
    void reopeningAnAlreadyOpenChatStillSendsTheReceiptImmediately() {
        var tdlib = new FakeTdlib(message(FIRST, false, "first"), message(FIRST, false, "first"));
        var tools = tdlib.tools(false);
        var args = JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID);

        tools.openById().handler().call(args, ignored -> {});
        int afterFirst = tdlib.requests.size();

        // новое сообщение и повторное открытие того же чата
        tdlib.page[0] = message(SECOND, false, "second");
        tdlib.head = message(SECOND, false, "second");
        tools.openById().handler().call(args, ignored -> {});

        List<TdApi.ViewMessages> later = tdlib.requests.subList(afterFirst, tdlib.requests.size()).stream()
                .filter(TdApi.ViewMessages.class::isInstance)
                .map(TdApi.ViewMessages.class::cast).toList();
        assertFalse(later.isEmpty(), "повторное открытие тоже должно отправить подтверждение");
        assertEquals(SECOND, tdlib.readThrough);
    }

    @Test
    void ackWithoutInboxUpdateDoesNotClaimItWasRead() {
        var tdlib = new FakeTdlib(message(FIRST, false, "first"));
        tdlib.updateInbox = false;
        var tools = tdlib.tools(false);
        var args = JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID);

        String result = tools.openById().handler().call(args, ignored -> {});
        assertTrue(result.contains("first"), result);
        assertTrue(result.contains("has not yet updated"), result);
    }

    @Test
    void explicitMarkReadUsesTheChatHeadEvenIfHistoryIsEmpty() {
        var tdlib = new FakeTdlib(message(LATEST, false, "newest"));
        var tools = tdlib.tools(false);
        var args = JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID);

        assertEquals("Chat marked as read.",
                tools.markChatRead(CHAT_ID).handler().call(args, ignored -> {}));
        assertEquals(LATEST, tdlib.readThrough);
    }

    @Test
    void leaveOnReadValidatesTimeFirstAndIncludesTheActualChatHead(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var tdlib = new FakeTdlib(message(LATEST, false, "newest"), message(FIRST, false, "old"));
        var tools = tdlib.tools(false);
        var reminders = new ru.rainedev.raine.memory.DeferredReplies(dir.resolve("reminders"));
        tools.deferredReplies(reminders);
        var args = JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID);
        var leave = tools.leaveOnReadTool();
        for (int bad : List.of(-1, 0, 4, 601)) {
            args.put("come_back_in_minutes", bad);
            assertThrows(IllegalArgumentException.class, () -> leave.call(args));
        }
        assertTrue(tdlib.receipts().isEmpty());
        assertEquals(Long.MAX_VALUE, reminders.millisUntilNext(0));
        tdlib.updateInbox = false;
        String result = leave.call(args.put("come_back_in_minutes", 5));
        assertTrue(result.contains("not yet confirmed"), result);
        assertTrue(result.contains("5 min"), result);
        assertTrue(Arrays.stream(tdlib.receipts().getLast().messageIds).anyMatch(id -> id == LATEST));
        assertTrue(reminders.millisUntilNext(0) > Duration.ofMinutes(4).toMillis());
        assertTrue(reminders.millisUntilNext(0) <= Duration.ofMinutes(5).toMillis());
    }

    @Test
    void cannotPromiseAReminderWhenTheStoreIsUnavailable() {
        var tdlib = new FakeTdlib(message(LATEST, false, "newest"));
        var tools = tdlib.tools(false);
        var args = JsonNodeFactory.instance.objectNode().put("chat_id", CHAT_ID);
        assertTrue(tools.leaveOnReadTool().call(args).startsWith("Not executed"));
        assertTrue(tdlib.receipts().isEmpty());
    }

    @Test
    void canRepeatAnAddressToConfirmIt() {
        String address = "улица академика королева, дом 12";
        var incoming = message(FIRST, false, address);
        var tdlib = new FakeTdlib(incoming, incoming);
        var tools = tdlib.tools(false);
        tools.observeIncoming(incoming);

        String reply = "точно улица академика королева, дом 12?";
        var args = JsonNodeFactory.instance.objectNode().put("text", reply).put("typos", 0);
        String result = tools.send(CHAT_ID).handler().call(args, ignored -> {});

        assertTrue(result.contains("Message sent"), result);
        var send = (TdApi.SendMessage) tdlib.requests.get(tdlib.first(TdApi.SendMessage.class));
        assertEquals(reply, assertInstanceOf(TdApi.InputMessageText.class, send.inputMessageContent).text.text);
    }

    @Test
    void longExplanationGoesThroughInOneMessage() {
        var tdlib = new FakeTdlib(null);
        String reply = "я ещё дома, ключи оставила в другой куртке\n"
                + "пока искала последний автобус ушел\n"
                + "давай я к тебе у метро подойду, чтоб тебе обратно за мной не идти?";
        assertTrue(reply.length() > 100);
        assertSingleMessage(tdlib, reply);
    }

    @Test
    void punctuationIsLeftToTheModelInChatsAndChannels() {
        for (boolean channel : List.of(false, true)) {
            var tdlib = new FakeTdlib(null);
            tdlib.channel = channel;
            assertSingleMessage(tdlib, "там так и написано — «перенос на 18:30». я проверила.");
        }
    }

    private static void assertSingleMessage(FakeTdlib tdlib, String text) {
        var args = JsonNodeFactory.instance.objectNode().put("text", text).put("typos", 0);
        String result = tdlib.tools(false).send(CHAT_ID).call(args);
        assertTrue(result.contains("Message sent"), result);
        var sends = tdlib.requests.stream().filter(TdApi.SendMessage.class::isInstance)
                .map(TdApi.SendMessage.class::cast).toList();
        assertEquals(1, sends.size());
        var content = assertInstanceOf(TdApi.InputMessageText.class, sends.getFirst().inputMessageContent);
        assertEquals(text, content.text.text);
    }

    @Test
    void telegramLimitsStillApplyBeforeTypingOrUploading() {
        var tdlib = new FakeTdlib(null);
        var send = tdlib.tools(false).send(CHAT_ID);
        var args = JsonNodeFactory.instance.objectNode().put("text", "а".repeat(4097));
        assertThrows(LowQualityException.class, () -> send.call(args));
        args.put("photo_filename", "test.jpg").put("text", "а".repeat(1025));
        assertThrows(LowQualityException.class, () -> send.call(args));
        assertFalse(tdlib.requests.stream().anyMatch(TdApi.SendMessage.class::isInstance));
        assertFalse(tdlib.requests.stream().anyMatch(TdApi.SendChatAction.class::isInstance));
    }

    @Test
    void alternateMessageToolsStillRejectOversizedText() {
        var tdlib = new FakeTdlib(null);
        var tools = tdlib.tools(false);
        var args = JsonNodeFactory.instance.objectNode().put("text", "я".repeat(4097))
                .put("schedule_date", Integer.MAX_VALUE).put("user_id", CHAT_ID).put("gift_id", 5);
        for (var tool : List.of(tools.sendSilentMessage(CHAT_ID), tools.sendScheduledMessage(CHAT_ID),
                tools.sendGift())) {
            assertThrows(LowQualityException.class, () -> tool.call(args), tool.name());
        }
        assertFalse(tdlib.requests.stream().anyMatch(TdApi.SendMessage.class::isInstance));
        assertFalse(tdlib.requests.stream().anyMatch(TdApi.SendGift.class::isInstance));
    }

    @Test
    void changingStoryAudienceDoesNotShareMutableSettings() {
        var fake = new FakeTdlib(null);
        var tools = fake.tools(false);
        var args = JsonNodeFactory.instance.objectNode().put("privacy", "contacts");
        assertTrue(tools.setStoryPrivacy().call(args).startsWith("Story privacy set"));
        var contacts = assertInstanceOf(TdApi.StoryPrivacySettingsContacts.class, fake.telegram.storyPrivacy());
        assertArrayEquals(new long[0], contacts.exceptUserIds);

        var selected = new TdApi.StoryPrivacySettingsSelectedUsers(new long[]{10});
        fake.telegram.storyPrivacy(selected);
        selected.userIds[0] = 20;
        var first = assertInstanceOf(TdApi.StoryPrivacySettingsSelectedUsers.class, fake.telegram.storyPrivacy());
        assertArrayEquals(new long[]{10}, first.userIds);
        first.userIds[0] = 30;
        assertArrayEquals(new long[]{10},
                assertInstanceOf(TdApi.StoryPrivacySettingsSelectedUsers.class, fake.telegram.storyPrivacy()).userIds);
    }

    @Test
    void malformedCustomAudienceLeavesPreviousSelectionInPlace() {
        var fake = new FakeTdlib(null);
        var tools = fake.tools(false);
        for (String invalid : List.of("0", "-21", "42,", ",")) {
            var args = JsonNodeFactory.instance.objectNode().put("privacy", "custom").put("custom_user_ids", invalid);
            assertFalse(tools.setStoryPrivacy().call(args).startsWith("Story privacy set"), invalid);
            assertInstanceOf(TdApi.StoryPrivacySettingsEveryone.class, fake.telegram.storyPrivacy());
        }
    }

    @Test
    void savedMessagesAndKnownBotsDoNotCreateSocialReminders(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var fake = new FakeTdlib(null);
        var tools = fake.tools(false);
        var pending = new ru.rainedev.raine.memory.PendingReplies(dir.resolve("pending"));
        var deferred = new ru.rainedev.raine.memory.DeferredReplies(dir.resolve("deferred"));
        tools.pendingReplies(pending);
        tools.deferredReplies(deferred);
        fake.bot = true;
        fake.telegram.nameOf(CHAT_ID);
        for (long id : new long[]{SELF_ID, CHAT_ID}) {
            var sent = message(FIRST, true, "скину потом");
            sent.chatId = id;
            var send = new TdApi.SendMessage();
            send.chatId = id;
            var content = new TdApi.InputMessageText();
            content.text = ((TdApi.MessageText) sent.content).text;
            send.inputMessageContent = content;
            fake.delivery.execute(send, () -> CompletableFuture.completedFuture(sent));
            tools.reconcileConfirmed();
            assertEquals(0, pending.waitingCount(), "chat " + id);
            assertTrue(deferred.due(0).isEmpty());
        }
    }

    private static TdApi.Message message(long id, boolean outgoing, String text) {
        var message = new TdApi.Message();
        message.id = id;
        message.chatId = CHAT_ID;
        message.isOutgoing = outgoing;
        message.senderId = new TdApi.MessageSenderUser(outgoing ? SELF_ID : CHAT_ID);
        var content = new TdApi.MessageText();
        content.text = new TdApi.FormattedText(text, new TdApi.TextEntity[0]);
        message.content = content;
        return message;
    }

    private static final class FakeTdlib implements Telegram.Requests {
        final TelegramDelivery delivery = new TelegramDelivery(null, Clock.systemUTC(), Duration.ofSeconds(1), Duration.ZERO);
        final List<TdApi.Function<?>> requests = new ArrayList<>();
        TdApi.Message head;
        final TdApi.Message[] page;
        int opens;
        long readThrough;
        boolean updateInbox = true;
        boolean channel;
        boolean bot;
        Telegram telegram;

        FakeTdlib(TdApi.Message head, TdApi.Message... page) {
            this.head = head;
            this.page = page;
            delivery.connection(true);
        }

        TelegramTools tools(boolean readOnly) {
            var me = new TdApi.User();
            me.id = SELF_ID;
            telegram = new Telegram(this, CompletableFuture.completedFuture(me), "Yukiko", delivery);
            TelegramActions actions = new TelegramActions.Live(telegram);
            var screen = new ChatScreen(new MessageFormatter(id -> "user " + id, MessageFormatter.ReplyLookup.NONE));
            return new TelegramTools(telegram, actions, screen, null);
        }

        List<TdApi.ViewMessages> receipts() {
            return requests.stream().filter(TdApi.ViewMessages.class::isInstance)
                    .map(TdApi.ViewMessages.class::cast).toList();
        }

        int first(Class<?> type) {
            return requests.indexOf(requests.stream().filter(type::isInstance).findFirst().orElseThrow());
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request) {
            requests.add(request);
            TdApi.Object response = switch (request) {
                case TdApi.GetChat get -> {
                    var chat = new TdApi.Chat();
                    chat.id = get.chatId;
                    chat.title = "Personal chat";
                    if (channel) {
                        var type = new TdApi.ChatTypeSupergroup();
                        type.isChannel = true;
                        chat.type = type;
                    } else {
                        chat.type = new TdApi.ChatTypePrivate(get.chatId);
                    }
                    chat.lastMessage = head;
                    chat.lastReadInboxMessageId = readThrough;
                    yield chat;
                }
                case TdApi.GetChatHistory history ->
                        new TdApi.Messages(page.length, history.fromMessageId == 0 ? page : new TdApi.Message[0]);
                case TdApi.OpenChat ignored -> {
                    opens++;
                    yield new TdApi.Ok();
                }
                case TdApi.CloseChat ignored -> {
                    opens--;
                    yield new TdApi.Ok();
                }
                case TdApi.ViewMessages view -> {
                    assertTrue(view.forceRead);
                    assertInstanceOf(TdApi.MessageSourceChatHistory.class, view.source);
                    if (updateInbox) {
                        readThrough = Math.max(readThrough,
                                Arrays.stream(view.messageIds).max().orElseThrow());
                    }
                    yield new TdApi.Ok();
                }
                case TdApi.GetMessage ignored -> head;
                case TdApi.EditMessageLiveLocation ignored -> head;
                case TdApi.SetOption ignored -> new TdApi.Ok();
                case TdApi.SendChatAction ignored -> new TdApi.Ok();
                case TdApi.SendMessage send -> message(SECOND, true,
                        ((TdApi.InputMessageText) send.inputMessageContent).text.text);
                case TdApi.GetUser ignored -> {
                    var user = new TdApi.User();
                    if (bot) user.type = new TdApi.UserTypeBot();
                    yield user;
                }
                default -> throw new AssertionError("Unexpected TDLib request: "
                        + request.getClass().getSimpleName());
            };
            return CompletableFuture.completedFuture((T) response);
        }
    }

    @Test void aNewerIncomingMessagePreventsDeferralOfOldHistory(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var tools = new FakeTdlib(message(FIRST, false, "old")).tools(false);
        var reminders = new ru.rainedev.raine.memory.DeferredReplies(dir.resolve("deferred"));
        tools.deferredReplies(reminders);
        tools.observeIncoming(message(SECOND, false, "newer"));
        var result = tools.leaveOnRead(CHAT_ID, "title").call(JsonNodeFactory.instance.objectNode());
        assertTrue(result.contains("newer message"), result);
        assertEquals(Long.MAX_VALUE, reminders.millisUntilNext(0));
    }

    @Test void delayedConfirmationUsesTheOriginalTelegramTimestamp(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var fake = new FakeTdlib(null);
        var tools = fake.tools(false);
        var pending = new ru.rainedev.raine.memory.PendingReplies(dir.resolve("pending"));
        var deferred = new ru.rainedev.raine.memory.DeferredReplies(dir.resolve("deferred"));
        tools.pendingReplies(pending);
        tools.deferredReplies(deferred);
        var sent = message(FIRST, true, "скину потом");
        sent.date = (int) java.time.Instant.now().getEpochSecond() - 90;
        var send = new TdApi.SendMessage();
        send.chatId = CHAT_ID;
        var content = new TdApi.InputMessageText();
        content.text = ((TdApi.MessageText) sent.content).text;
        send.inputMessageContent = content;
        fake.delivery.execute(send, () -> CompletableFuture.completedFuture(sent));
        tools.reconcileConfirmed();
        assertEquals(1, pending.waitingCount());
        assertTrue(deferred.millisUntilNext(0) < Long.MAX_VALUE);
        var answer = message(SECOND, false, "хорошо");
        answer.date = sent.date + 5;
        tools.observeIncoming(answer);
        assertEquals(0, pending.waitingCount());
        assertEquals(Long.MAX_VALUE, deferred.millisUntilNext(0));
    }

    @Test void canStopOnlyOurLiveLocationInTheCurrentChatEvenAfterRestart() {
        for (int scenario = 0; scenario < 4; scenario++) {
            var fake = new FakeTdlib(null);
            var box = new Toolbox(fake.tools(false).openById());
            box.invoke(List.of(call("open_chat_by_id", "{\"chat_id\":42}")));
            fake.head = message(FIRST, scenario != 1, "other content");
            if (scenario != 2) fake.head.content = new TdApi.MessageLiveLocation();
            if (scenario == 3) fake.head.chatId++;
            var result = box.invoke(List.of(call("stop_live_location", "{\"message_id\":" + FIRST + "}")));
            assertEquals(scenario == 0, fake.requests.stream().anyMatch(TdApi.EditMessageLiveLocation.class::isInstance));
            assertEquals(scenario == 0, result.getFirst().content().equals("Live location stopped."), result.toString());
        }
    }
}
