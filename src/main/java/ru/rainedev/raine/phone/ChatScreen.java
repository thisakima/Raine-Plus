package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;
import java.util.List;

/**
 * «Экран открытого чата»: то, что Raine видит, открыв переписку.
 * Шапка, сами сообщения и указания, как себя вести в чате этого типа.
 */
public final class ChatScreen {

    private final MessageFormatter formatter;

    /** Приписки к сообщениям истории — подключаются снаружи. */
    private final List<HistoryNote> notes = new java.util.ArrayList<>();

    /** У скольких последних сообщений разглядывать вложения. Внутренняя
     *  константа: конфигом больше не задаётся. Прежний дефолт 8 не действовал —
     *  разбор всегда упирался в бюджет четырёх свежих сообщений. */
    public static final int RECENT_DEPTH = 4;

    /**
     * Сколько знаков истории отдавать модели за одно открытие чата. Описания
     * вложений бывают огромными (страница кода, длинное видео), и без предела
     * один «open» выедал весь контекст момента — она не успевала ничего
     * ответить. Старое отрезаем, свежее оставляем: разговор идёт с конца.
     */
    private static final int MAX_HISTORY_CHARS = 12_000;

    public MessageFormatter formatter() {
        return formatter;
    }

    public ChatScreen(MessageFormatter formatter) {
        this.formatter = formatter;
    }

    public ChatScreen note(HistoryNote note) {
        notes.add(note);
        return this;
    }

    /**
     * @param text текст для модели
     * @param kind тип чата — по нему вызывающий решает, какие инструменты выдать
     * @param attachments нативные картинки свежих сообщений (пустой vision_model):
     *        байты уходят в разговор основной модели, а не текстовым описанием
     */
    public record Screen(String text, ChatKind kind,
                         java.util.List<ru.rainedev.raine.llm.Message.Attachment> attachments) {
        public Screen(String text, ChatKind kind) {
            this(text, kind, java.util.List.of());
        }
    }

    /** @param messages от старых к новым — порядок чтения переписки */
    public Screen render(TdApi.Chat chat, List<TdApi.Message> messages, MessageFormatter.ChatView view) {
        return render(chat, messages, view, false);
    }

    public Screen render(TdApi.Chat chat, List<TdApi.Message> messages, MessageFormatter.ChatView view,
                         boolean canPostInChannel) {
        ChatKind kind = ChatKind.of(chat);

        String header = "You switched to the chat \"%s\" in Telegram (chat_id=%d). You see last messages:\n"
                .formatted(ControlMarkers.attr(chat.title), chat.id)
                + "Messages with own=\"you\" are YOURS — you wrote them. Everything else is other people: "
                + "never treat their words as your own, never claim you said them, and never answer "
                + "as if a message from someone else were written by you.\n";
        List<String> renderedMessages = new java.util.ArrayList<>(messages.size());

        if (messages.isEmpty()) {
            renderedMessages.add("This chat is empty. There is no visible conversation history.\n");
        }

        // вложения свежих сообщений разглядываются заранее и все сразу: по одному
        // это минута молчания, пока собеседник смотрит на непрочитанное
        // Свежее в приоритете: последние сообщения — контекст, старые —
        // фон. Раньше она отвечала сообщению пятидесятилетней давности из
        // середины истории, потому что вся история выглядела одинаково
        // свежей. Теперь разговор читается от конца: последние несколько
        // разобраны полностью, всё раньше — только тип вложения.
        int from = Math.max(0, messages.size() - RECENT_DEPTH);
        List<TdApi.Message> recent = messages.subList(from, messages.size());
        // Прогреваем только то, чьё текстовое описание реально попадёт в
        // контекст: при нативном зрении фото/стикеры идут байтами, а
        // голосовые, кружки и звук видео всё равно нужно разобрать — и
        // лучше параллельно, чем по очереди в рендере.
        var warm = recent.stream()
                .filter(formatter.media()::needsTextWarmup)
                .toList();
        if (!warm.isEmpty()) {
            MediaAhead.look(formatter.media(), warm);
        }

        for (TdApi.Message message : messages) {
            String rendered = recent.contains(message)
                    ? formatter.formatForConversation(message, view)
                    : formatter.formatBriefly(message, view);
            for (HistoryNote note : notes) {
                rendered = note.addTo(chat, message, rendered);
            }
            renderedMessages.add(rendered);
        }

        StringBuilder text = new StringBuilder(header);
        int first = renderedMessages.size();
        int length = 0;
        while (first > 0) {
            int next = renderedMessages.get(first - 1).length();
            // Always keep the newest message whole, even if it exceeds the budget.
            if (first < renderedMessages.size() && length + next > MAX_HISTORY_CHARS) break;
            length += next;
            first--;
        }
        if (first > 0) {
            text.append("(Earlier messages are omitted — you see the most recent part of the chat.)\n");
        }
        for (int i = first; i < renderedMessages.size(); i++) text.append(renderedMessages.get(i));

        text.append("\nChat type: ").append(kind.name()).append('\n');
        text.append("Read the latest exchange first. A reply, correction, or follow-up can refer to an older message. "
                + "Consider who it addresses and whether the point was already answered. "
                + "If you reply to someone in a group, set reply_to_message_id to that exact message.\n");
        // пояснение, что физически можно в чате такого типа: она не должна
        // пытаться ответить в канал или гадать, чем личный чат отличается
        text.append(switch (kind) {
            case DM -> "This is a private chat with %s.\n".formatted(ControlMarkers.attr(chat.title));
            case GROUP -> ("This is a group chat called \"%s\". People may be talking to each other. "
                    + "You can read along without taking up a question to the room.\n")
                    .formatted(ControlMarkers.attr(chat.title));
            case CHANNEL -> canPostInChannel
                    ? "You can publish posts in this channel. For a comment under a post, use its linked discussion.\n"
                    : "You can react, share a post (#forward_message), or save it to your meme box. "
                            + "If a post has a linked discussion, you can comment there.\n";
        });
        // Нативные вложения: свежие фото (только они попадают в бюджет выше)
        // уезжают байтами — модель видит их сама в этот же ход. Старые
        // сообщения картинок не несут: иначе одна история съела бы всё.
        java.util.List<ru.rainedev.raine.llm.Message.Attachment> attachments = new java.util.ArrayList<>();
        // renderedMessages может быть длиннее messages (пустой чат даёт одну
        // заглушку): индекс в messages только внутри реального диапазона.
        // Начинаем с max(first, from): сообщения из бюджета по символам, но
        // старше RECENT_DEPTH, рендерились briefly (без разбора вложений) —
        // а nativeImages для них декодировал бы кадры видео впустую и
        // прикладывал бы картинки, которых в тексте нет.
        int nativeFrom = Math.max(first, from);
        for (int i = nativeFrom; i < Math.min(renderedMessages.size(), messages.size()); i++) {
            TdApi.Message message = messages.get(i);
            attachments.addAll(formatter.nativeImages(message));
        }
        if (!attachments.isEmpty()) {
            text.append("The last ").append(attachments.size())
                    .append(" image(s) above are attached — you see them yourself, in order.\n");
        }
        return new Screen(text.toString(), kind, java.util.List.copyOf(attachments));
    }
}
