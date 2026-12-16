package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class PrivateCallHistoryTest {

    private static final long CALLER = 42;

    @Test
    void includesOnlyRecentReadPrivateTextAndConfirmedOutgoingText() {
        int now = (int) Instant.now().getEpochSecond();
        var chat = new TdApi.Chat();
        chat.id = CALLER;
        chat.type = new TdApi.ChatTypePrivate(CALLER);
        chat.lastReadInboxMessageId = 25;
        // каждое из этих сообщений не должно попасть в контекст звонка
        var tooOld = message(40, CALLER, now - 90_000, true);
        var forwarded = message(30, CALLER, now, true);
        forwarded.forwardInfo = new TdApi.MessageForwardInfo();
        var selfDestruct = message(29, CALLER, now, true);
        selfDestruct.selfDestructType = new TdApi.MessageSelfDestructTypeTimer(60);
        var scheduled = message(28, CALLER, now, true);
        scheduled.schedulingState = new TdApi.MessageSchedulingStateSendAtDate(now + 600, 0);
        var unreadIncoming = message(27, CALLER, now, false);
        var foreignChat = message(26, 999, now, false);
        var pending = message(16, CALLER, now, true);
        pending.sendingState = new TdApi.MessageSendingStatePending();
        var source = new LocalHistory(chat, tooOld, forwarded, selfDestruct, scheduled,
                unreadIncoming, foreignChat, message(25, CALLER, now, false),
                message(24, CALLER, now, true), message(23, CALLER, now, true),
                message(22, CALLER, now, true), message(21, CALLER, now, true),
                message(20, CALLER, now, true), message(19, CALLER, now, true),
                message(18, CALLER, now, true), message(17, CALLER, now, true),
                pending);

        var exchange = source.telegram().recentPrivateExchange(CALLER);

        // подходят девять сообщений (17–25), но в промпт идут шесть самых свежих
        assertEquals(List.of(20L, 21L, 22L, 23L, 24L, 25L),
                exchange.stream().map(m -> m.id).toList());
        assertEquals(List.of(TdApi.GetChat.class, TdApi.GetChatHistory.class), source.requests);
    }

    @Test
    void protectedPrivateChatDoesNotEnterCallContext() {
        var chat = new TdApi.Chat();
        chat.id = CALLER;
        chat.type = new TdApi.ChatTypePrivate(CALLER);
        chat.hasProtectedContent = true;
        var source = new LocalHistory(chat);

        assertTrue(source.telegram().recentPrivateExchange(CALLER).isEmpty());
        assertEquals(List.of(TdApi.GetChat.class), source.requests);
    }

    private static TdApi.Message message(long id, long chat, int date, boolean outgoing) {
        var result = new TdApi.Message();
        result.id = id;
        result.chatId = chat;
        result.date = date;
        result.isOutgoing = outgoing;
        result.content = new TdApi.MessageText(new TdApi.FormattedText("встречаемся в семь", null), null, null);
        return result;
    }

    private static final class LocalHistory implements Telegram.Requests {
        private final TdApi.Chat chat;
        private final TdApi.Message[] messages;
        private final List<Class<?>> requests = new ArrayList<>();

        LocalHistory(TdApi.Chat chat, TdApi.Message... messages) {
            this.chat = chat;
            this.messages = messages;
        }

        Telegram telegram() {
            var self = new TdApi.User();
            self.id = 7;
            return new Telegram(this, CompletableFuture.completedFuture(self), "Yukiko", new TelegramDelivery(null));
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request) {
            requests.add(request.getClass());
            TdApi.Object response = switch (request) {
                case TdApi.GetChat lookup -> {
                    assertEquals(CALLER, lookup.chatId);
                    yield chat;
                }
                case TdApi.GetChatHistory history -> {
                    assertEquals(CALLER, history.chatId);
                    assertTrue(history.onlyLocal);
                    yield new TdApi.Messages(messages.length, messages);
                }
                default -> throw new AssertionError(request.getClass());
            };
            return CompletableFuture.completedFuture((T) response);
        }
    }
}
