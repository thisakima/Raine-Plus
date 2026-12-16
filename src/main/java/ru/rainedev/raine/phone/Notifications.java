package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;

/**
 * Текст уведомления — то, что Raine видит, не открывая чат.
 * <p>
 * Содержимое здесь есть, но урезанное: одна строка и обрезка по длине. Это
 * не переписка, а то, что видно в превью списка чатов. Отвечать по превью
 * нельзя — за ним не видно ни контекста, ни вложения, и именно из этого
 * получались ответы «ну оно везде так» на вопрос по скриншоту.
 * <p>
 * Раньше содержимого не было вовсе («как на экране блокировки»), и она
 * решала, отвечать ли, зная только «тебе написали в группе». Живой человек
 * видит хотя бы строчку и по ней понимает, про что речь.
 */
public final class Notifications {

    private Notifications() {}

    /** Открывающий тег: по нему же уведомление ищут, когда чат уже открыт и оно устарело. */
    public static String openingTag(long chatId) {
        return "<notification chat_id=\"%d\">\n".formatted(chatId);
    }

    public static String directMessage(TdApi.Chat chat) {
        return directMessage(chat, 0);
    }

    /**
     * @param dateSeconds когда сообщение пришло (эпоха, сек). 0 — не знаем.
     *                    Человек замечает, что сообщение пролежало полчаса:
     *                    без этой строки она отвечает так, будто оно только что пришло
     */
    public static String directMessage(TdApi.Chat chat, long dateSeconds) {
        return directMessage(chat, dateSeconds, "");
    }

    /**
     * Личное сообщение с превью текста.
     * <p>
     * Превью — чтобы понять, про что речь, не открывая чат. Но отвечать по
     * нему нельзя: выше него в переписке лежит то, на что человек отвечает,
     * и без этого ответ выходит не в тему.
     */
    public static String directMessage(TdApi.Chat chat, long dateSeconds, String messageText) {
        StringBuilder body = new StringBuilder("You received a direct message from %s (chat_id = %d)"
                .formatted(ControlMarkers.attr(chat.title), chat.id) + sentWhen(dateSeconds));
        appendPreview(body, messageText);
        return wrap(chat.id, body.toString());
    }

    public static String groupMessage(TdApi.Chat chat, String senderName, long senderId, String messageText, String replyContext) {
        return groupMessage(chat, senderName, senderId, messageText, replyContext, 0);
    }

    public static String groupMessage(TdApi.Chat chat, String senderName, long senderId, String messageText,
                                      String replyContext, long dateSeconds) {
        StringBuilder body = new StringBuilder();
        body.append("%s (user_id = %d) sent a message in group chat \"%s\" (chat_id = %d)"
                .formatted(ControlMarkers.attr(senderName), senderId, ControlMarkers.attr(chat.title), chat.id));
        body.append(sentWhen(dateSeconds));

        if (replyContext != null && !replyContext.isBlank()) {
            body.append("\n[Reply to: ").append(ControlMarkers.sanitize(oneLine(replyContext))).append("]");
        }

        if (messageText != null && !messageText.isBlank()) {
            appendPreview(body, messageText);
        }

        body.append("\nThis is a mention or a reply to you. Read the exchange if you want to pick it up.");

        return wrap(chat.id, body.toString());
    }

    public static String channelPost(TdApi.Chat chat) {
        return channelPost(chat, "");
    }

    /**
     * Новый пост в канале, с превью.
     * <p>
     * Без превью она знала только «канал что-то опубликовал» — и решала,
     * открывать ли, наугад. Живой подписчик видит первую строчку в списке
     * и по ней понимает, интересно ли ему.
     */
    public static String channelPost(TdApi.Chat chat, String messageText) {
        StringBuilder body = new StringBuilder("Channel \"%s\" (chat_id=%d) created a new post"
                .formatted(ControlMarkers.attr(chat.title), chat.id));
        appendPreview(body, messageText);
        return wrap(chat.id, body.toString());
    }

    /**
     * Превью текста в уведомлении — одна строка, обрезанная по длине.
     * <p>
     * Обрезка по кодовым точкам: substring режет эмодзи пополам и оставляет
     * полусуррогат. Переводы строк нейтрализуем — иначе отправитель подделает
     * вторую «нашу» строку уведомления.
     */
    private static void appendPreview(StringBuilder body, String messageText) {
        if (messageText == null || messageText.isBlank()) {
            return;
        }
        String preview = ControlMarkers.cut(oneLine(messageText), 160);
        body.append("\nMessage: ").append(ControlMarkers.sanitize(preview));
    }

    /** Чужой текст в одну строку: переводы строк ломали структуру уведомления. */
    private static String oneLine(String text) {
        return text.replace('\r', ' ').replace('\n', ' ').strip();
    }

    /** «Sent N min ago» — факт о том, сколько сообщение пролежало. */
    private static String sentWhen(long dateSeconds) {
        if (dateSeconds <= 0) {
            return "";
        }
        String ago = TimeAgo.of(dateSeconds);
        // «just now» ничего не добавляет: свежесть и так очевидна
        return "just now".equals(ago) ? "" : "\nSent " + ago + ".";
    }

    /**
     * Хвост уведомления: что делать дальше.
     * <p>
     * Главное здесь — «сначала открой чат». Превью выше — одна строка, и по
     * ней не видно ни того, на что человек отвечает, ни что было до. Ответ,
     * написанный по превью, всегда не в тему: именно из этого получались
     * «ну оно везде так» на вопрос по скриншоту.
     * <p>
     * Текст короткий намеренно: эта приписка едет в каждом уведомлении, а
     * промпт и без неё большой. Длинная инструкция на каждое сообщение — это
     * не только токены, но и «инструкционный» тон, по которому её видно.
     */
    private static String wrap(long chatId, String body) {
        return openingTag(chatId) + body + "\n</notification>\n"
                + "This is only a preview. If you want to pick it up, open the chat with "
                + "#open_chat_by_id (chat_id above) to see the exchange and attachments. "
                + "#leave_on_read is available if you mean to come back later.";
    }
}
