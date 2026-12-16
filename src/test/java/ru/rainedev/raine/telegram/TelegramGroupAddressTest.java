package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class TelegramGroupAddressTest {

    private static final long GROUP = -100;
    private static final long ME = 12;

    @Test
    void quotingAnotherChatDoesNotCountAsAReplyHere() {
        var original = message(5);
        original.isOutgoing = true;
        var reply = replyTo(original);
        var target = (TdApi.MessageReplyToMessage) reply.replyTo;
        target.chatId = GROUP - 1;
        assertFalse(telegram(original).addressedToMe(reply));
        reply.containsUnreadMention = true;
        assertTrue(telegram(original).addressedToMe(reply));
    }

    @Test
    void unreadSearchIgnoresReadMentionsAndOtherChats() {
        var old = message(10);
        var other = message(30);
        other.chatId = GROUP - 1;
        old.containsUnreadMention = other.containsUnreadMention = true;
        var chat = new TdApi.Chat();
        chat.id = GROUP;
        chat.lastReadInboxMessageId = 10;
        chat.lastMessage = other;
        chat.unreadMentionCount = 1;
        var telegram = telegram(new TdApi.FoundChatMessages(2, new TdApi.Message[]{old, other}, 0));
        assertTrue(telegram.unreadGroupAddress(chat).isEmpty());
    }

    @Test
    void aMentionBelongsToOneMessageEvenIfAnotherMessageIsNewer() {
        TdApi.Message mention = message(10);
        mention.containsUnreadMention = true;
        TdApi.Message conversation = message(20);
        Telegram telegram = telegram(new TdApi.FoundChatMessages(1, new TdApi.Message[]{mention}, 0));
        var chat = new TdApi.Chat();
        chat.id = GROUP;
        chat.lastMessage = conversation;
        chat.unreadMentionCount = 1;

        assertFalse(telegram.addressedToMe(conversation));
        assertTrue(telegram.addressedToMe(mention));
        assertEquals(mention, telegram.unreadGroupAddress(chat).orElseThrow());
    }

    @Test
    void aReplyToHerIsDirectEvenWithoutTheMentionFlag() {
        TdApi.Message own = message(10);
        own.senderId = new TdApi.MessageSenderUser(ME);
        TdApi.Message reply = replyTo(own);
        Telegram telegram = telegram(own);
        var chat = new TdApi.Chat();
        chat.id = GROUP;
        chat.lastMessage = reply;

        assertTrue(telegram.addressedToMe(reply));
        assertEquals(reply, telegram.unreadGroupAddress(chat).orElseThrow());
        chat.lastReadInboxMessageId = reply.id;
        assertTrue(telegram.unreadGroupAddress(chat).isEmpty());
    }

    @Test
    void aReplyToSomeoneElseIsJustPartOfTheGroupConversation() {
        TdApi.Message other = message(10);
        TdApi.Message reply = replyTo(other);
        Telegram telegram = telegram(other);
        var chat = new TdApi.Chat();
        chat.id = GROUP;
        chat.lastMessage = reply;

        assertFalse(telegram.addressedToMe(reply));
        assertTrue(telegram.unreadGroupAddress(chat).isEmpty());
    }

    private static TdApi.Message message(long id) {
        var result = new TdApi.Message();
        result.id = id;
        result.chatId = GROUP;
        result.senderId = new TdApi.MessageSenderUser(23);
        return result;
    }

    private static TdApi.Message replyTo(TdApi.Message original) {
        var target = new TdApi.MessageReplyToMessage();
        target.messageId = original.id;
        TdApi.Message reply = message(original.id + 10);
        reply.replyTo = target;
        return reply;
    }

    private static Telegram telegram(TdApi.Object result) {
        var me = new TdApi.User();
        me.id = ME;
        var tdlib = new Telegram.Requests() {
            @Override
            @SuppressWarnings("unchecked")
            public <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request) {
                if (request instanceof TdApi.SearchChatMessages search) {
                    assertEquals(GROUP, search.chatId);
                    assertEquals("", search.query);
                    assertInstanceOf(TdApi.SearchMessagesFilterUnreadMention.class, search.filter);
                    assertInstanceOf(TdApi.FoundChatMessages.class, result);
                } else {
                    var message = assertInstanceOf(TdApi.GetMessage.class, request);
                    assertEquals(GROUP, message.chatId);
                    assertEquals(assertInstanceOf(TdApi.Message.class, result).id, message.messageId);
                }
                return CompletableFuture.completedFuture((T) result);
            }
        };
        var delivery = new TelegramDelivery(null, Clock.systemUTC(), Duration.ofSeconds(1), Duration.ZERO);
        delivery.connection(true);
        return new Telegram(tdlib, CompletableFuture.completedFuture(me), "Yukiko", delivery);
    }
}
