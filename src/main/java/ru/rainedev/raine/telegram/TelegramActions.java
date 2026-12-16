package ru.rainedev.raine.telegram;

import it.tdlight.jni.TdApi;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Всё, что меняет состояние на стороне Telegram, собрано здесь.
 * <p>
 * Отдельный интерфейс нужен ради безопасного режима: пока аккаунтом
 * пользуется другой клиент, второму нельзя ни писать, ни открывать чаты —
 * открытие пометит сообщения прочитанными на весь аккаунт.
 */
public interface TelegramActions {

    /** @return server-confirmed message ID; unconfirmed sends throw. */
    long sendMessage(long chatId, String text, Long replyToMessageId);

    /**
     * Отправляет сообщение с поддержкой premium (custom) эмодзи в тексте.
     * Формат в тексте: :custom:1234567890: — будет заменено на соответствующую
     * сущность customEmoji. Обычный текст остаётся без изменений.
     */
    long sendMessageWithCustomEmojis(long chatId, String text, Long replyToMessageId);

    /**
     * То же, но с темой форума: в группах-форумах сообщение живёт в теме,
     * и без topic_id оно уйдёт в общий чат, а не туда, куда она хотела.
     */
    default long sendMessageWithCustomEmojis(long chatId, String text, Long replyToMessageId,
                                             Integer topicId) {
        return sendTextInTopic(chatId, text, replyToMessageId, forumTopic(topicId));
    }

    default long sendTextInTopic(long chatId, String text, Long replyToMessageId, TdApi.MessageTopic topic) {
        return sendMessageWithCustomEmojis(chatId, text, replyToMessageId);
    }

    static TdApi.MessageTopic forumTopic(Integer topicId) {
        return topicId != null && topicId > 0 ? new TdApi.MessageTopicForum(topicId) : null;
    }

    void openChat(long chatId);

    void closeChat(long chatId);

    /** Снимает «печатает...»: иначе индикатор висит ещё несколько секунд после ухода. */
    void stopTyping(long chatId);

    default void stopTyping(long chatId, TdApi.MessageTopic topic) { stopTyping(chatId); }

    void markRead(long chatId, long[] messageIds, TdApi.MessageSource source);

    /** Индикатор «печатает…» — тоже видимое действие на аккаунте. */
    void typing(long chatId);

    default void typing(long chatId, TdApi.MessageTopic topic) { typing(chatId); }

    /** «Записывает голосовое…» — собеседник видит это и ждёт. */
    void recordingVoice(long chatId);

    default void recordingVoice(long chatId, TdApi.MessageTopic topic) { recordingVoice(chatId); }

    void react(long chatId, long messageId, String emoji);


    /** Все сообщения разом: в Telegram это одна связка, а не несколько пересылок. */
    void forward(long toChatId, long fromChatId, long[] messageIds);

    /**
     * Пересылка с выбором: copy=true отправляет копию без пометки «переслано»,
     * а topic_id кладёт её в нужную тему форума.
     */
    default void forward(long toChatId, long fromChatId, long[] messageIds,
                         boolean copy, Integer topicId) {
        forward(toChatId, fromChatId, messageIds);
    }

    void deleteMessage(long chatId, long messageId);

    /** Удаление нескольких сообщений одной операцией. */
    default void deleteMessages(long chatId, long[] messageIds) {
        for (long id : messageIds) {
            deleteMessage(chatId, id);
        }
    }

    /** Текст правится одним методом, подпись к медиа — другим. */
    void editText(long chatId, long messageId, String text, boolean isMedia);

    /**
     * Правка подписи с сохранением её положения над/под медиа. Отдельный
     * метод, потому что TDLib по умолчанию сбрасывает showCaptionAboveMedia
     * в false, и правка молча переворачивала подпись.
     */
    default void editText(long chatId, long messageId, String text, boolean isMedia,
                          boolean showCaptionAboveMedia) {
        editText(chatId, messageId, text, isMedia);
    }

    void blockAndLeave(long chatId);

    /** Подписка на канал или вход в группу. Результат — честный, с причиной. */
    Telegram.JoinOutcome joinChat(long chatId);

    /** То же по ссылке t.me/... — публичный ник или приглашение из bio. */
    Telegram.JoinOutcome joinChatByLink(String link);

    long sendSticker(long chatId, Telegram.StickerRef sticker, Long replyToMessageId);

    default long sendSticker(long chatId, Telegram.StickerRef sticker, Long replyToMessageId,
                             Integer topicId) {
        return sendStickerInTopic(chatId, sticker, replyToMessageId, forumTopic(topicId));
    }

    default long sendStickerInTopic(long chatId, Telegram.StickerRef sticker, Long replyId, TdApi.MessageTopic topic) {
        return sendSticker(chatId, sticker, replyId);
    }

    void saveSticker(Telegram.StickerRef sticker);

    void saveContact(long userId, String firstName, String lastName);

    long sendVoice(long chatId, java.nio.file.Path file, int seconds);

    default long sendVoice(long chatId, java.nio.file.Path file, int seconds, Integer topicId) {
        return sendVoice(chatId, file, seconds, null, forumTopic(topicId));
    }

    default long sendVoice(long chatId, java.nio.file.Path file, int seconds, Long replyId, TdApi.MessageTopic topic) {
        return sendVoice(chatId, file, seconds);
    }

    long sendPhoto(long chatId, java.nio.file.Path file, String caption);

    default long sendPhoto(long chatId, java.nio.file.Path file, String caption, Integer topicId) {
        return sendPhoto(chatId, file, caption, null, forumTopic(topicId));
    }

    default long sendPhoto(long chatId, java.nio.file.Path file, String caption, Long replyId, TdApi.MessageTopic topic) {
        return sendPhoto(chatId, file, caption);
    }

    /** Видео в чат — например, смешной ролик подруге. */
    long sendVideo(long chatId, java.nio.file.Path file, String caption);

    default long sendVideo(long chatId, java.nio.file.Path file, String caption, Integer topicId) {
        return sendVideo(chatId, file, caption, null, forumTopic(topicId));
    }

    default long sendVideo(long chatId, java.nio.file.Path file, String caption, Long replyId, TdApi.MessageTopic topic) {
        return sendVideo(chatId, file, caption);
    }

    /** Гифка в чат — из сохранённых. */
    long sendAnimation(long chatId, Telegram.AnimationRef animation, String caption);

    default long sendAnimation(long chatId, Telegram.AnimationRef animation, String caption,
                               Integer topicId) {
        return sendAnimation(chatId, animation, caption, null, forumTopic(topicId));
    }

    default long sendAnimation(long chatId, Telegram.AnimationRef animation, String caption,
                               Long replyId, TdApi.MessageTopic topic) {
        return sendAnimation(chatId, animation, caption);
    }

    /** Опрос. Люди в каналах и группах их постят постоянно. */
    long sendPoll(long chatId, Polls.Draft draft, Integer topicId);

    /** Ответ на чужую историю — уходит в личку автору. */
    void replyToStory(long chatId, int storyId, String text);

    /** Проголосовать в опросе. Люди голосуют в чужих опросах постоянно. */
    void votePoll(long chatId, long messageId, int[] optionIds);

    void uploadingPhoto(long chatId);

    default void uploadingPhoto(long chatId, TdApi.MessageTopic topic) { uploadingPhoto(chatId); }

    /** «Загружает видео…» — видно, пока ролик уходит в чат. */
    void uploadingVideo(long chatId);

    default void uploadingVideo(long chatId, TdApi.MessageTopic topic) { uploadingVideo(chatId); }

    /** Статус «в сети». По нему собеседник видит, спит она или нет. */
    void setOnline(boolean online);

    /** Действует по-настоящему. */
    final class Live implements TelegramActions {

        private static final Logger log = LoggerFactory.getLogger(Live.class);

        private final Telegram telegram;

        /** Спросить и дождаться ответа, но не бесконечно. */
        private <T extends TdApi.Object> T ask(TdApi.Function<T> request) {
            if (request instanceof TdApi.GetChat) {
                return telegram.read(request);
            }
            return telegram.perform(request);
        }

        public Live(Telegram telegram) {
            this.telegram = telegram;
        }

        @Override
        public long sendMessage(long chatId, String text, Long replyToMessageId) {
            TdApi.InputMessageText content = new TdApi.InputMessageText();
            content.text = new TdApi.FormattedText(text, new TdApi.TextEntity[0]);

            TdApi.SendMessage request = new TdApi.SendMessage();
            request.chatId = chatId;
            request.inputMessageContent = content;
            if (replyToMessageId != null) {
                TdApi.InputMessageReplyToMessage replyTo = new TdApi.InputMessageReplyToMessage();
                replyTo.messageId = replyToMessageId;
                request.replyTo = replyTo;
            }
            return ask(request).id;
        }

        @Override
        public long sendMessageWithCustomEmojis(long chatId, String text, Long replyToMessageId) {
            return sendTextInTopic(chatId, text, replyToMessageId, null);
        }

        @Override
        public long sendTextInTopic(long chatId, String text, Long replyToMessageId, TdApi.MessageTopic topic) {
            TdApi.InputMessageText content = new TdApi.InputMessageText();
            content.text = telegram.formattedText(text);

            TdApi.SendMessage request = new TdApi.SendMessage();
            request.chatId = chatId;
            request.inputMessageContent = content;
            request.topicId = topic;
            if (replyToMessageId != null) {
                TdApi.InputMessageReplyToMessage replyTo = new TdApi.InputMessageReplyToMessage();
                replyTo.messageId = replyToMessageId;
                request.replyTo = replyTo;
            }
            return ask(request).id;
        }

        @Override
        public void openChat(long chatId) {
            telegram.confirmUiAction(new TdApi.OpenChat(chatId));
        }

        @Override
        public void closeChat(long chatId) {
            telegram.confirmUiAction(new TdApi.CloseChat(chatId));
        }

        @Override
        public void stopTyping(long chatId) {
            stopTyping(chatId, null);
        }

        @Override
        public void stopTyping(long chatId, TdApi.MessageTopic topic) {
            // null вместо действия TDLib не принимает: «печатает…» висело
            // до серверного таймаута. Отменяется именно ChatActionCancel.
            chatAction(chatId, topic, new TdApi.ChatActionCancel());
        }

        @Override
        public void markRead(long chatId, long[] messageIds, TdApi.MessageSource source) {
            if (messageIds.length > 0) {
                telegram.confirmUiAction(new TdApi.ViewMessages(chatId, messageIds, source, true));
            }
        }

        @Override
        public void typing(long chatId) {
            typing(chatId, null);
        }

        @Override
        public void typing(long chatId, TdApi.MessageTopic topic) {
            chatAction(chatId, topic, new TdApi.ChatActionTyping());
        }

        @Override
        public void recordingVoice(long chatId) {
            recordingVoice(chatId, null);
        }

        @Override
        public void recordingVoice(long chatId, TdApi.MessageTopic topic) {
            chatAction(chatId, topic, new TdApi.ChatActionRecordingVoiceNote());
        }

        private void chatAction(long chatId, TdApi.MessageTopic topic, TdApi.ChatAction action) {
            telegram.transientAction(new TdApi.SendChatAction(chatId, topic, "", action));
        }


        @Override
        public void react(long chatId, long messageId, String emoji) {
            telegram.reactWith(chatId, messageId, emoji);
        }

        @Override
        public void forward(long toChatId, long fromChatId, long[] messageIds) {
            forward(toChatId, fromChatId, messageIds, false, null);
        }

        @Override
        public void forward(long toChatId, long fromChatId, long[] messageIds,
                            boolean copy, Integer topicId) {
            TdApi.ForwardMessages request = new TdApi.ForwardMessages();
            request.chatId = toChatId;
            request.fromChatId = fromChatId;
            request.messageIds = messageIds;
            // именно пересылка, с указанием источника, а не копия чужого текста
            // от своего имени; copy=true — наоборот, копия без пометки
            request.sendCopy = copy;
            request.removeCaption = false;
            if (topicId != null && topicId > 0) {
                request.topicId = new TdApi.MessageTopicForum(topicId);
            }
            ask(request);
        }

        @Override
        public void deleteMessage(long chatId, long messageId) {
            deleteMessages(chatId, new long[] {messageId});
        }

        @Override
        public void deleteMessages(long chatId, long[] messageIds) {
            TdApi.DeleteMessages request = new TdApi.DeleteMessages();
            request.chatId = chatId;
            request.messageIds = messageIds;
            request.revoke = true;
            ask(request);
        }

        @Override
        public void editText(long chatId, long messageId, String text, boolean isMedia) {
            editText(chatId, messageId, text, isMedia, false);
        }

        @Override
        public void editText(long chatId, long messageId, String text, boolean isMedia,
                             boolean showCaptionAboveMedia) {
            TdApi.FormattedText formatted = telegram.formattedText(text);
            if (isMedia) {
                // подпись к фото или видео правится своим методом, иначе TDLib отказывает
                TdApi.EditMessageCaption request = new TdApi.EditMessageCaption();
                request.chatId = chatId;
                request.messageId = messageId;
                request.caption = formatted;
                // не сбрасываем положение подписи, которое выбрал автор
                request.showCaptionAboveMedia = showCaptionAboveMedia;
                ask(request);
                return;
            }
            TdApi.InputMessageText content = new TdApi.InputMessageText();
            content.text = formatted;
            TdApi.EditMessageText request = new TdApi.EditMessageText();
            request.chatId = chatId;
            request.messageId = messageId;
            request.inputMessageContent = content;
            ask(request);
        }

        @Override
        public long sendSticker(long chatId, Telegram.StickerRef sticker, Long replyToMessageId) {
            return sendSticker(chatId, sticker, replyToMessageId, null);
        }

        @Override
        public long sendStickerInTopic(long chatId, Telegram.StickerRef sticker, Long replyToMessageId,
                                       TdApi.MessageTopic topic) {
            TdApi.InputMessageSticker content = new TdApi.InputMessageSticker();
            // по удалённому идентификатору, а не по локальному: локальный привязан
            // к сессии и после перезапуска указывает в пустоту
            TdApi.InputSticker inputSticker = new TdApi.InputSticker();
            if (sticker.remoteId().isEmpty()) {
                inputSticker.sticker = new TdApi.InputFileId(sticker.fileId());
            } else {
                inputSticker.sticker = new TdApi.InputFileRemote(sticker.remoteId());
            }
            content.sticker = inputSticker;
            content.emoji = sticker.emoji();

            TdApi.SendMessage request = new TdApi.SendMessage();
            request.chatId = chatId;
            request.inputMessageContent = content;
            applyTarget(request, replyToMessageId, topic);
            return ask(request).id;
        }

        @Override
        public void saveSticker(Telegram.StickerRef sticker) {
            TdApi.AddFavoriteSticker request = new TdApi.AddFavoriteSticker();
            request.sticker = sticker.remoteId().isEmpty()
                    ? new TdApi.InputFileId(sticker.fileId())
                    : new TdApi.InputFileRemote(sticker.remoteId());
            ask(request);
        }

        @Override
        public void saveContact(long userId, String firstName, String lastName) {
            telegram.addContact(userId, firstName, lastName);
        }

        @Override
        public long sendPhoto(long chatId, java.nio.file.Path file, String caption) {
            return sendPhoto(chatId, file, caption, null);
        }

        @Override
        public long sendPhoto(long chatId, java.nio.file.Path file, String caption, Long replyId, TdApi.MessageTopic topic) {
            TdApi.InputPhoto photo = new TdApi.InputPhoto();
            photo.photo = new TdApi.InputFileLocal(file.toAbsolutePath().toString());

            TdApi.InputMessagePhoto content = new TdApi.InputMessagePhoto();
            content.photo = photo;
            if (caption != null && !caption.isBlank()) {
                content.caption = telegram.formattedText(caption);
            }

            TdApi.SendMessage request = new TdApi.SendMessage();
            request.chatId = chatId;
            request.inputMessageContent = content;
            applyTarget(request, replyId, topic);
            return ask(request).id;
        }

        @Override
        public long sendVideo(long chatId, java.nio.file.Path file, String caption) {
            return sendVideo(chatId, file, caption, null);
        }

        @Override
        public long sendVideo(long chatId, java.nio.file.Path file, String caption, Long replyId, TdApi.MessageTopic topic) {
            TdApi.InputVideo video = new TdApi.InputVideo();
            video.video = new TdApi.InputFileLocal(file.toAbsolutePath().toString());
            video.addedStickerFileIds = new int[0];
            // ширину, высоту и длительность Telegram определит сам по файлу
            video.supportsStreaming = true;

            TdApi.InputMessageVideo content = new TdApi.InputMessageVideo();
            content.video = video;
            if (caption != null && !caption.isBlank()) {
                content.caption = telegram.formattedText(caption);
            }

            TdApi.SendMessage request = new TdApi.SendMessage();
            request.chatId = chatId;
            request.inputMessageContent = content;
            applyTarget(request, replyId, topic);
            return ask(request).id;
        }

        @Override
        public long sendPoll(long chatId, Polls.Draft draft, Integer topicId) {
            var limit = telegram.read(new TdApi.GetOption("poll_answer_count_max"));
            if (limit instanceof TdApi.OptionValueInteger max && max.value > 0 && draft.options().size() > max.value) {
                throw new IllegalArgumentException("Telegram allows at most " + max.value + " options. No poll was created.");
            }
            return ask(Polls.createRequest(chatId, topicId, draft, telegram::formattedText)).id;
        }

        @Override
        public void replyToStory(long chatId, int storyId, String text) {
            TdApi.InputMessageText content = new TdApi.InputMessageText();
            content.text = telegram.formattedText(text);

            TdApi.SendMessage request = new TdApi.SendMessage();
            request.chatId = chatId;
            request.replyTo = new TdApi.InputMessageReplyToStory(chatId, storyId);
            request.inputMessageContent = content;
            ask(request);
        }

        @Override
        public void votePoll(long chatId, long messageId, int[] optionIds) {
            ask(new TdApi.SetPollAnswer(chatId, messageId, optionIds));
            telegram.forgetMessage(chatId, messageId);
        }

        @Override
        public void setOnline(boolean online) {
            TdApi.SetOption request = new TdApi.SetOption();
            request.name = "online";
            request.value = new TdApi.OptionValueBoolean(online);
            telegram.transientAction(request);
        }

        @Override
        public void uploadingPhoto(long chatId) {
            uploadingPhoto(chatId, null);
        }

        @Override
        public void uploadingPhoto(long chatId, TdApi.MessageTopic topic) {
            chatAction(chatId, topic, new TdApi.ChatActionUploadingPhoto());
        }

        @Override
        public void uploadingVideo(long chatId) {
            uploadingVideo(chatId, null);
        }

        @Override
        public void uploadingVideo(long chatId, TdApi.MessageTopic topic) {
            chatAction(chatId, topic, new TdApi.ChatActionUploadingVideo());
        }

        @Override
        public long sendVoice(long chatId, java.nio.file.Path file, int seconds) {
            return sendVoice(chatId, file, seconds, null);
        }

        @Override
        public long sendVoice(long chatId, java.nio.file.Path file, int seconds, Long replyId, TdApi.MessageTopic topic) {
            TdApi.InputMessageVoiceNote content = new TdApi.InputMessageVoiceNote();
            TdApi.InputVoiceNote voiceNote = new TdApi.InputVoiceNote();
            voiceNote.voiceNote = new TdApi.InputFileLocal(file.toAbsolutePath().toString());
            voiceNote.duration = seconds;
            content.voiceNote = voiceNote;

            TdApi.SendMessage request = new TdApi.SendMessage();
            request.chatId = chatId;
            request.inputMessageContent = content;
            applyTarget(request, replyId, topic);
            return ask(request).id;
        }

        @Override
        public long sendAnimation(long chatId, Telegram.AnimationRef animation, String caption) {
            return sendAnimation(chatId, animation, caption, null);
        }

        @Override
        public long sendAnimation(long chatId, Telegram.AnimationRef animation, String caption,
                                  Long replyId, TdApi.MessageTopic topic) {
            TdApi.InputMessageAnimation content = new TdApi.InputMessageAnimation();
            content.animation = animation.remoteId().isEmpty()
                    ? new TdApi.InputAnimation(new TdApi.InputFileId(animation.fileId()), null, new int[0],
                            animation.duration(), animation.width(), animation.height())
                    : new TdApi.InputAnimation(new TdApi.InputFileRemote(animation.remoteId()), null, new int[0],
                            animation.duration(), animation.width(), animation.height());
            if (caption != null && !caption.isBlank()) {
                content.caption = telegram.formattedText(caption);
            }
            TdApi.SendMessage request = new TdApi.SendMessage();
            request.chatId = chatId;
            request.inputMessageContent = content;
            applyTarget(request, replyId, topic);
            return ask(request).id;
        }

        private static void applyTarget(TdApi.SendMessage request, Long replyId, TdApi.MessageTopic topic) {
            request.topicId = topic;
            request.replyTo = replyId == null ? null : new TdApi.InputMessageReplyToMessage(replyId, null, 0, null);
        }

        @Override
        public void blockAndLeave(long chatId) {
            TdApi.Chat chat = ask(new TdApi.GetChat(chatId));

            // Блокировать можно только пользователя или супергруппу/канал.
            // Для обычной группы TDLib отвечает 400 «Basic group chats can't
            // be blocked», и раньше это исключение не давало даже выйти из неё.
            boolean canBlock = chat.type instanceof TdApi.ChatTypePrivate
                    || chat.type instanceof TdApi.ChatTypeSecret
                    || chat.type instanceof TdApi.ChatTypeSupergroup;
            if (canBlock) {
                TdApi.SetMessageSenderBlockList request = new TdApi.SetMessageSenderBlockList();
                // в личке блокируют человека, а не чат: с типом чата запрос проходит,
                // но никого не блокирует
                long userId = chat.type instanceof TdApi.ChatTypePrivate priv ? priv.userId
                        : chat.type instanceof TdApi.ChatTypeSecret secret ? secret.userId : 0;
                request.senderId = userId != 0
                        ? new TdApi.MessageSenderUser(userId)
                        : new TdApi.MessageSenderChat(chatId);
                request.blockList = new TdApi.BlockListMain();
                ask(request);
            }

            // из группы и канала просто уходят. Секретный чат — тоже личка:
            // LeaveChat для него не действие, а ошибка. Ошибку выхода не
            // глотаем: иначе инструмент отвечает «Chat blocked», хотя чат
            // остался на месте (для обычной группы выйти — единственное,
            // что вообще происходит).
            if (!(chat.type instanceof TdApi.ChatTypePrivate)
                    && !(chat.type instanceof TdApi.ChatTypeSecret)) {
                ask(new TdApi.LeaveChat(chatId));
            }
        }

        @Override
        public Telegram.JoinOutcome joinChat(long chatId) {
            Telegram.JoinOutcome outcome = telegram.joinChatDetailed(chatId);
            if (outcome.joined()) {
                log.info("Подписалась на чат {}", chatId);
            }
            return outcome;
        }

        @Override
        public Telegram.JoinOutcome joinChatByLink(String link) {
            Telegram.JoinOutcome outcome = telegram.joinByLink(link);
            if (outcome.joined()) {
                // ссылка-приглашение — токен доступа: хэш в лог не пишем
                log.info("Подписалась по ссылке {}", Telegram.maskInvite(link));
            }
            return outcome;
        }
    }


}
