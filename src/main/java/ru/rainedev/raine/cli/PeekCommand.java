package ru.rainedev.raine.cli;

import it.tdlight.client.SimpleTelegramClient;
import it.tdlight.jni.TdApi;
import java.time.Instant;

/**
 * Заглянуть в Telegram глазами самой Raine и ничего не делать.
 * <p>
 * Когда она не отвечает, первый вопрос — дошло ли сообщение вообще. По логу
 * этого не видно: если событие не пришло, в логе просто пусто, и непонятно,
 * молчит клиент или молчит собеседник. Здесь видно то же, что видит она:
 * список чатов, непрочитанное и последние реплики.
 */
public final class PeekCommand {

    private static final int CHATS = 15;
    private static final int MESSAGES = 5;

    private PeekCommand() {}

    public static void run(SimpleTelegramClient client) {
        TdApi.User me = await(client.send(new TdApi.GetMe()));
        System.out.printf("Я: %s %s (id %d)%n",
                me.firstName == null ? "" : me.firstName,
                me.lastName == null ? "" : me.lastName, me.id);

        TdApi.GetChats request = new TdApi.GetChats();
        request.chatList = new TdApi.ChatListMain();
        request.limit = CHATS;
        // chatIds у TDLib — опциональный массив: null на пустом списке, и
        // отладочная команда падала бы NPE вместо честного «чатов нет»
        long[] chatIds = await(client.send(request)).chatIds;
        if (chatIds == null) chatIds = new long[0];
        System.out.println("Чатов в списке: " + chatIds.length);

        for (long chatId : chatIds) {
            TdApi.Chat chat = await(client.send(new TdApi.GetChat(chatId)));
            System.out.printf("%n— %s (chat_id %d), непрочитанных %d%n",
                    chat.title, chat.id, chat.unreadCount);
            if (chat.lastMessage != null) {
                System.out.printf("  последнее: %s%n", describe(chat.lastMessage));
            }
        }
    }

    /**
     * Ждём ответ Telegram с таймаутом: без него отладочная команда может
     * зависнуть навсегда, если клиент не отвечает.
     */
    private static <T> T await(java.util.concurrent.CompletableFuture<T> future) {
        try {
            return future.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException("Telegram не ответил за 30 с");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ожидание прервано", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("Telegram вернул ошибку", e.getCause());
        }
    }

    private static String describe(TdApi.Message message) {
        // formattedText и его текст бывают null (сообщение без текста,
        // недокачанный объект): без проверки «peek» падал на первом таком
        String text = message.content instanceof TdApi.MessageText content
                && content.text != null && content.text.text != null
                ? content.text.text
                : message.content == null ? "?" : message.content.getClass().getSimpleName();
        long sender = message.senderId instanceof TdApi.MessageSenderUser user ? user.userId : 0;
        return "[%s] от %d%s: %s".formatted(
                Instant.ofEpochSecond(message.date), sender,
                message.isOutgoing ? " (моё)" : "", text);
    }
}
