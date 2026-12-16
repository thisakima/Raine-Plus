package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.Optional;

/**
 * Превращает сообщение Telegram в разметку, которую видит модель.
 * <p>
 * Это часть имитации телефона: модель не работает с объектами Telegram,
 * она «читает переписку» в виде тегов {@code <message sender="..">}.
 */
public final class MessageFormatter {

    /** Разрешает имя по идентификатору пользователя или чата. */
    @FunctionalInterface
    public interface NameResolver {
        String nameOf(long id);
    }

    /**
     * Подсказка пола по идентификатору. Пустая строка — неизвестно.
     * «f» — женский, «m» — мужской. Нужна, чтобы модель не писала
     * «он сказал» про девушку или «она написал» про парня.
     */
    @FunctionalInterface
    public interface GenderResolver {
        String genderOf(long id);

        GenderResolver UNKNOWN = id -> "";
    }

    /** Достаёт сообщение, на которое отвечают. Пусто, если удалено или недоступно. */
    @FunctionalInterface
    public interface ReplyLookup {
        Optional<TdApi.Message> find(long chatId, long messageId);

        ReplyLookup NONE = (chatId, messageId) -> Optional.empty();
    }

    /**
     * Время сообщений показывается в локальной зоне сервера, а не в UTC.
     * Иначе модель видит «02:00» у сообщения, отправленного в 05:00 по Москве,
     * и начинает путаться: «он написал в 5 утра» / «сейчас 2 ночи».
     */
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
                    .withZone(java.time.ZoneId.systemDefault());

    private final NameResolver names;
    private final ReplyLookup replies;
    private final MediaDescriber media;
    private final GenderResolver genders;
    private final java.util.function.LongPredicate knownTelegramBot;

    public MessageFormatter(NameResolver names, ReplyLookup replies) {
        this(names, replies, MediaDescriber.NONE, GenderResolver.UNKNOWN);
    }

    public MessageFormatter(NameResolver names, ReplyLookup replies, MediaDescriber media) {
        this(names, replies, media, GenderResolver.UNKNOWN);
    }

    public MessageFormatter(NameResolver names, ReplyLookup replies, MediaDescriber media,
                            GenderResolver genders) {
        this(names, replies, media, genders, id -> false);
    }

    public MessageFormatter(NameResolver names, ReplyLookup replies, MediaDescriber media,
                            GenderResolver genders, java.util.function.LongPredicate knownTelegramBot) {
        this.names = names;
        this.replies = replies;
        this.media = media;
        this.genders = genders;
        this.knownTelegramBot = knownTelegramBot;
    }

    /**
     * Состояние чата, нужное для разметки.
     *
     * @param myId                    идентификатор самой Raine — её сообщения не помечаются непрочитанными
     * @param lastReadInboxMessageId  граница прочитанного
     */
    public record ChatView(long myId, long lastReadInboxMessageId) {}

    MediaDescriber media() {
        return media;
    }

    /**
     * Нативная картинка сообщения (пустой vision_model): байты для вложения
     * в разговор основной модели. Null, если нативности нет или это не фото.
     */
    public ru.rainedev.raine.llm.Message.Attachment nativeImage(TdApi.Message message) {
        var all = nativeImages(message);
        return all.isEmpty() ? null : all.get(0);
    }

    /** Все нативные вложения сообщения (фото — одно, видео — кадры). */
    public java.util.List<ru.rainedev.raine.llm.Message.Attachment> nativeImages(TdApi.Message message) {
        if (message == null) return java.util.List.of();
        if (media instanceof ru.rainedev.raine.vision.TelegramMedia tm) {
            // Один и тот же объект сообщения в проходе рендера спрашивается
            // дважды: format() — «нативное ли это медиа, чтобы не дублировать
            // текст», и ChatScreen — «байты в разговор». Для видео каждый
            // повтор — полное покадровое декодирование (секунды CPU и
            // скачивание файла). Ключ — сам объект (identity): TDLib-объекты
            // равны по значению, и WeakHashMap по equals склеил бы разные
            // экземпляры одного сообщения — поэтому IdentityHashMap. Слабость
            // не нужна: потолок 64 и clear() держат кэш коротким, а рендер
            // одного чата — десятки сообщений.
            java.util.List<ru.rainedev.raine.llm.Message.Attachment> hit =
                    nativeCache.get(message);
            if (hit != null) return hit;
            java.util.List<ru.rainedev.raine.llm.Message.Attachment> fresh =
                    tm.nativeImages(message);
            if (nativeCache.size() > MAX_NATIVE_CACHE) nativeCache.clear();
            nativeCache.put(message, fresh);
            return fresh;
        }
        return java.util.List.of();
    }

    private static final int MAX_NATIVE_CACHE = 64;
    private final java.util.Map<TdApi.Message, java.util.List<ru.rainedev.raine.llm.Message.Attachment>>
            nativeCache = Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    public String format(TdApi.Message message, ChatView view) {
        return format(message, view, "message", false, false);
    }

    /**
     * Разметка для экрана чата, где байты нативных вложений действительно
     * уйдут модели. Только здесь описание можно подавлять; текстовые
     * инструменты (поиск, прокрутка) байтов не прикладывают и обязаны
     * получить описание словами.
     */
    public String formatForConversation(TdApi.Message message, ChatView view) {
        return format(message, view, "message", false, true);
    }

    /**
     * @param isTarget пометка «вот это искали» ставится атрибутом в самом теге,
     *                 а не строкой сверху: так она не путается с содержимым
     *                 соседнего сообщения
     */
    public String format(TdApi.Message message, ChatView view, boolean isTarget) {
        return format(message, view, "message", isTarget, false);
    }

    /**
     * То же, но без разглядывания вложений: у старых сообщений в истории видно
     * только их тип. Разобрать десяток картинок стоит минуту, а разговор идёт
     * про последние из них — за остальными всегда можно вернуться поиском.
     */
    public String formatBriefly(TdApi.Message message, ChatView view) {
        return new MessageFormatter(names, replies, MediaDescriber.NONE, genders, knownTelegramBot).format(message, view);
    }

    private String format(TdApi.Message message, ChatView view, String tag) {
        return format(message, view, tag, false, false);
    }

    private String format(TdApi.Message message, ChatView view, String tag, boolean isTarget) {
        return format(message, view, tag, isTarget, false);
    }

    private String format(TdApi.Message message, ChatView view, String tag, boolean isTarget,
                          boolean attachmentsAttached) {
        StringBuilder attributes = new StringBuilder(tag)
                .append(isTarget ? " target" : "")
                .append(" message_id=\"").append(message.id).append('"')
                .append(" date=\"").append(DATE.format(Instant.ofEpochSecond(message.date))).append('"');

        if (message.sendingState instanceof TdApi.MessageSendingStatePending) {
            attributes.append(" sending_state=\"PENDING_NOT_CONFIRMED\"");
        } else if (message.sendingState instanceof TdApi.MessageSendingStateFailed) {
            attributes.append(" sending_state=\"FAILED_NOT_SENT\"");
        }
        long senderId = senderId(message.senderId);
        if (message.topicId instanceof TdApi.MessageTopicForum forum) {
            attributes.append(" topic_id=\"").append(forum.forumTopicId).append('"');
        }
        // Пост в своём канале идёт от MessageSenderChat: senderId != myId,
        // но isOutgoing=true. Пересланное ею — не её текст: иначе форвард
        // чужого поста получал own="you" и модель приписывала его себе.
        boolean mine = (message.isOutgoing && message.forwardInfo == null)
                || senderId == view.myId();
        if (!mine && message.id > view.lastReadInboxMessageId()) {
            attributes.append(" unread");
        }
        // Свои сообщения видны модели как свои: без пометки она путает
        // чужие реплики со своими (и наоборот) и «цитирует» собеседника.
        if (mine) {
            attributes.append(" own=\"you\"");
        }

        if (message.authorSignature != null && !message.authorSignature.isEmpty()) {
            attributes.append(" author_signature=\"").append(ControlMarkers.attr(message.authorSignature)).append('"');
        }

        appendSender(attributes, message, senderId);
        appendReactions(attributes, message);

        StringBuilder body = new StringBuilder();
        // вложенный reply_to разворачиваем только на один уровень, иначе цепочка ответов
        // раздувает контекст без пользы
        if (!"reply_to".equals(tag) && message.replyTo instanceof TdApi.MessageReplyToMessage reply) {
            long chatId = reply.chatId == 0 ? message.chatId : reply.chatId;
            // reply_to разворачивается с атрибутом автора оригинала: без него
            // модель теряла, чьё это сообщение, и приписывала его себе
            body.append(replies.find(chatId, reply.messageId)
                    .map(original -> format(original, view, "reply_to"))
                    .orElse("<reply_to>Удалённое сообщение</reply_to>\n"));
        }
        body.append(MessageContent.describe(message.content));

        // описание встаёт под вложением: сначала «прислал фото», потом что на нём
        // расшифровка голосового и описание картинки — тоже чужой текст,
        // и служебные маркеры в них так же недопустимы.
        // Нативное медиа (пустой vision_model) текст не дублирует: картинку
        // модель видит сама вложением, и описание под ней — двойная работа.
        // Кроме видео: кадры уходят байтами, а звук — только текстовой
        // расшифровкой, поэтому его описание нельзя выбрасывать.
        // Для reply_to вложения НЕ собираются (их нет в списке Screen.attachments):
        // подавлять описание там значило бы не дать модели ни картинки, ни текста.
        // Байты прикладывает только ChatScreen; поиск/прокрутка/окрестности
        // показывают сообщения текстом, и подавлять описание там значит
        // оставить модель без картинки и без слов о ней.
        boolean nativeMedia = attachmentsAttached && !"reply_to".equals(tag)
                && !nativeImages(message).isEmpty()
                && !media.videoNeedsText(message);
        String described = nativeMedia ? ""
                : ControlMarkers.sanitize(media.describe(message));
        if (!described.isBlank()) {
            body.append('\n').append(described.strip());
        }

        // Кнопки бота — часть сообщения: без них она видит текст, но не может
        // нажать «Да»/«Отмена». Данные callback наружу не отдаём, только номер
        // кнопки: нажимает она инструментом, а не текстом.
        if ("message".equals(tag)) {
            String buttons = describeButtons(message);
            if (!buttons.isEmpty()) {
                body.append('\n').append(buttons.strip());
            }
        }

        return "<%s>\n%s\n</%s>\n".formatted(attributes, body.toString().strip(), tag);
    }

    /** Список кнопок сообщения: номер, подпись и что кнопка делает. */
    private static String describeButtons(TdApi.Message message) {
        if (message.replyMarkup instanceof TdApi.ReplyMarkupInlineKeyboard keyboard) {
            if (keyboard.rows == null) {
                return "";
            }
            StringBuilder out = new StringBuilder("<buttons message_id=\"")
                    .append(message.id).append("\">\n");
            int index = 0;
            for (TdApi.InlineKeyboardButton[] row : keyboard.rows) {
                if (row == null) {
                    continue;   // элементы массивов в TDLib тоже опциональны
                }
                for (TdApi.InlineKeyboardButton button : row) {
                    if (button == null) {
                        continue;
                    }
                    out.append('[').append(index++).append("] ")
                            .append(ControlMarkers.attr(button.text == null ? "" : button.text))
                            .append(" | ").append(describeInline(button.type)).append('\n');
                }
            }
            return out.append("</buttons>\n").toString();
        }
        if (message.replyMarkup instanceof TdApi.ReplyMarkupShowKeyboard keyboard) {
            if (keyboard.rows == null) {
                return "";
            }
            StringBuilder out = new StringBuilder("<buttons message_id=\"")
                    .append(message.id).append("\" reply_keyboard=\"true\">\n");
            int index = 0;
            for (TdApi.KeyboardButton[] row : keyboard.rows) {
                if (row == null) {
                    continue;
                }
                for (TdApi.KeyboardButton button : row) {
                    if (button == null) {
                        continue;
                    }
                    out.append('[').append(index++).append("] ")
                            .append(ControlMarkers.attr(button.text == null ? "" : button.text))
                            .append(button.type instanceof TdApi.KeyboardButtonTypeText
                                    ? " | sends this text" : " | asks Telegram for data")
                            .append('\n');
                }
            }
            return out.append("</buttons>\n").toString();
        }
        return "";
    }

    private static String describeInline(TdApi.InlineKeyboardButtonType type) {
        if (type instanceof TdApi.InlineKeyboardButtonTypeCallback) {
            return "callback";
        }
        if (type instanceof TdApi.InlineKeyboardButtonTypeUrl url) {
            // url/copy-text — чужой текст внутри построчного блока: перевод
            // строки подделал бы строку-кнопку с другим индексом
            return "link: " + ControlMarkers.attr(url.url);
        }
        if (type instanceof TdApi.InlineKeyboardButtonTypeCopyText text) {
            return "copies: " + ControlMarkers.attr(text.text);
        }
        if (type instanceof TdApi.InlineKeyboardButtonTypeWebApp) {
            return "mini app";
        }
        return "button";
    }

    /**
     * Реакции показываются как в обычном клиенте: до трёх — с именами тех,
     * кто поставил, дальше — числом. Кто именно отреагировал, важнее счётчика:
     * по этому видно отношение конкретного человека.
     */
    private void appendReactions(StringBuilder attributes, TdApi.Message message) {
        if (message.interactionInfo == null || message.interactionInfo.reactions == null) {
            return;
        }
        // массив реакций в TDLib опциональный (null — штатное состояние):
        // без проверки NPE ронял весь рендер чата на первом же таком сообщении
        TdApi.MessageReaction[] list = message.interactionInfo.reactions.reactions;
        if (list == null) {
            return;
        }
        StringBuilder reactions = new StringBuilder();
        for (TdApi.MessageReaction reaction : list) {
            if (reaction == null) {
                continue;
            }
            String piece;
            if (reaction.type instanceof TdApi.ReactionTypeEmoji emoji) {
                piece = "(" + (emoji.emoji == null ? "" : emoji.emoji);
            } else if (reaction.type instanceof TdApi.ReactionTypeCustomEmoji custom) {
                // премиум-реакция: показываем id, чтобы она могла скопировать
                // и поставить себе такую же через react_with_emoji
                piece = "(premium custom:" + custom.customEmojiId;
            } else {
                continue;
            }
            if (!reactions.isEmpty()) {
                reactions.append(';');
            }
            reactions.append(piece);
            // В канале TDLib отдаёт пустой массив, а не null: старый код
            // печатал «(👍 by )» — пустую атрибуцию.
            boolean noNames = reaction.recentSenderIds == null || reaction.recentSenderIds.length == 0;
            if (reaction.totalCount > 3 || noNames) {
                reactions.append(' ').append(reaction.totalCount).append(')');
                continue;
            }
            java.util.List<String> reactors = new java.util.ArrayList<>();
            for (TdApi.MessageSender reactor : reaction.recentSenderIds) {
                // элементы массивов TDLib опциональны: null даёт пустое имя
                // и «by , Аня» вместо списка
                if (reactor == null) continue;
                String name = ControlMarkers.attr(names.nameOf(senderId(reactor)));
                if (!name.isBlank()) {
                    reactors.add(name);
                }
            }
            if (reactors.isEmpty()) {
                reactions.append(' ').append(reaction.totalCount).append(')');
                continue;
            }
            reactions.append(" by ").append(String.join(", ", reactors)).append(')');
        }
        if (!reactions.isEmpty()) {
            attributes.append(" reactions=\"").append(reactions).append('"');
        }
    }

    /**
     * Для Telegram отправитель пересланного — тот, кто переслал. Модель из-за этого
     * приписывает ему авторство, поэтому поля меняем местами: {@code sender} —
     * настоящий автор, {@code forwarded_by} — тот, кто поделился.
     */
    private void appendSender(StringBuilder attributes, TdApi.Message message, long senderId) {
        String senderName = names.nameOf(senderId);

        if (message.forwardInfo != null) {
            long originId = originId(message.forwardInfo.origin);
            if (originId != 0) {
                attributes.append(" sender=\"").append(ControlMarkers.attr(names.nameOf(originId))).append('"');
                if (message.forwardInfo.origin instanceof TdApi.MessageOriginUser) {
                    attributes.append(" sender_user_id=\"").append(originId).append('"');
                }
                if (message.forwardInfo.origin instanceof TdApi.MessageOriginUser && knownTelegramBot.test(originId)) {
                    attributes.append(" sender_type=\"telegram_bot\"");
                }
            } else {
                // переслал не человек, а канал без раскрытого автора: без пометки
                // сообщение в разметке остаётся вообще без отправителя
                attributes.append(" sender=\"(hidden author)\"");
            }
            if (senderName != null && !senderName.isBlank()) {
                attributes.append(" forwarded_by=\"").append(ControlMarkers.attr(senderName)).append('"');
            }
            return;
        }

        if (senderName != null && !senderName.isBlank()) {
            attributes.append(" sender=\"").append(ControlMarkers.attr(senderName)).append('"');
            String gender = genders.genderOf(senderId);
            if (!gender.isEmpty()) {
                // подсказка модели, чтобы не путала «он/она». «f» — женский,
                // «m» — мужской. Не всегда верно, но в большинстве случаев хватает
                attributes.append(" gender=\"").append(gender.equals("f") ? "female" : "male").append('"');
            }
        }
        if (message.senderId instanceof TdApi.MessageSenderUser) {
            attributes.append(" sender_user_id=\"").append(senderId).append('"');
        }
        if (message.senderId instanceof TdApi.MessageSenderUser && knownTelegramBot.test(senderId)) {
            attributes.append(" sender_type=\"telegram_bot\"");
        }
    }

    private static long senderId(TdApi.MessageSender sender) {
        return switch (sender) {
            case TdApi.MessageSenderUser user -> user.userId;
            case TdApi.MessageSenderChat chat -> chat.chatId;
            case null, default -> 0L;
        };
    }

    private static long originId(TdApi.MessageOrigin origin) {
        return switch (origin) {
            case TdApi.MessageOriginChannel channel -> channel.chatId;
            case TdApi.MessageOriginUser user -> user.senderUserId;
            case TdApi.MessageOriginChat chat -> chat.senderChatId;
            case null, default -> 0L;
        };
    }

}
