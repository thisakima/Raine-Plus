package ru.rainedev.raine.telegram;

import it.tdlight.client.SimpleTelegramClient;
import it.tdlight.jni.TdApi;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Фасад над TDLib. Вызовы блокирующие: цикл живёт на виртуальном потоке,
 * поэтому ожидание ответа ничего не стоит и код читается сверху вниз.
 */
public final class Telegram {

    private static final Logger log = LoggerFactory.getLogger(Telegram.class);

    @FunctionalInterface
    interface Requests {
        <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request);
    }

    private final Requests client;
    /** Журнал доставки: подтверждения, защита от повторов, статус связи. */
    private final TelegramDelivery delivery;
    private final long myId;
    private final String characterName;
    /** Пределы кэшей: без них память растёт всё время работы. */
    private static final int MAX_NAME_CACHE = 5000;
    private static final int MAX_CHAT_CACHE = 1000;

    private final Map<Long, String> nameCache = new ConcurrentHashMap<>();

    /**
     * Свойства чата спрашиваются по нескольку раз на каждое сообщение: заглушён ли,
     * закреплён ли, можно ли с ним говорить. Каждый такой вопрос — обращение
     * к Telegram, а их число ограничено.
     */
    private final Map<Long, Cached> chatCache = new ConcurrentHashMap<>();

    private record Cached(TdApi.Chat chat, long at) {
        boolean fresh() {
            return System.currentTimeMillis() - at < CHAT_CACHE_MILLIS;
        }
    }

    private static final long CHAT_CACHE_MILLIS = 15_000;

    /**
     * Одно и то же сообщение за ход спрашивается по нескольку раз: проверка
     * цитаты, пересылка, правка, удаление. Живёт столько же, сколько чат.
     */
    private final ShortLivedCache<String, TdApi.Message> messageCache = new ShortLivedCache<>(CHAT_CACHE_MILLIS);

    /** Ждём распознавание не дольше полуминуты: дальше разговор уже остыл.
     *  Секунда вместо половины: два опроса GetMessage в секунду на каждое
     *  голосовое — это лишний запрос к Telegram на пустом месте. */
    private static final long RECOGNITION_TICK = 1000;
    private static final int RECOGNITION_TIMEOUT_TICKS = 30;

    private final ShortLivedCache<Long, Boolean> premium = new ShortLivedCache<>(60_000);
    private final ShortLivedCache<Long, String> emojiBases = new ShortLivedCache<>(600_000);
    /** Official bot markers obtained while resolving sender names, not guesses about AI. */
    private final Map<Long, Boolean> knownBotTypes = new ConcurrentHashMap<>();

    public record EmojiChoice(long id, String emoji) {}

    private final Throttle throttle = new Throttle();

    /** Каждое обращение к Telegram проходит через ограничитель. */
    private Requests throttled() {
        throttle.allow();
        return client;
    }

    /**
     * Спросить Telegram и дождаться ответа — но не дольше разумного. Молчание
     * в ответ на один запрос иначе останавливает её целиком: она замирает
     * посреди хода и не отвечает никому.
     */
    private <T extends TdApi.Object> T ask(TdApi.Function<T> request) {
        return Await.reply(throttled().send(request), request.getClass().getSimpleName());
    }

    public Telegram(SimpleTelegramClient client, String characterName) {
        this(client, characterName, new TelegramDelivery(null));
    }

    public Telegram(SimpleTelegramClient client, String characterName, TelegramDelivery delivery) {
        this(client::send, client.getMeAsync(), characterName, delivery);
    }

    Telegram(Requests client, CompletableFuture<TdApi.User> self, String characterName, TelegramDelivery delivery) {
        this.client = client;
        this.delivery = delivery;
        this.characterName = characterName;
        // не join(): если TDLib подвиснет на старте, бот не должен
        // зависнуть навсегда — ждём с таймаутом и падаем с внятной ошибкой
        TdApi.User me = Await.reply(self, "GetMe", java.time.Duration.ofSeconds(60));
        this.myId = me.id;
    }

    public long myId() {
        return myId;
    }

    public TelegramDelivery delivery() { return delivery; }

    /** All durable account mutations share confirmation and duplicate protection. */
    public <T extends TdApi.Object> T perform(TdApi.Function<T> request) {
        throttle.allow();
        return delivery.execute(request, () -> client.send(request));
    }

    /**
     * Read-only request. It must not go through the delivery journal: otherwise
     * a second identical read within the duplicate window is rejected as if it
     * were a repeated mutation.
     */
    public <T extends TdApi.Object> T read(TdApi.Function<T> request) {
        return ask(request);
    }

    /**
     * Действие, которое не является доставкой: звонки и участие в групповом
     * звонке.
     * <p>
     * Журнал доставки здесь вреден с двух сторон. Его окно дублей считает
     * повторный звонок тому же человеку «already sent» и не даёт перезвонить
     * десять минут. А запись, застрявшая в UNKNOWN после таймаута, блокирует
     * все остальные исходящие до ручной сверки. Повторный звонок — новое
     * действие, а не повтор сообщения, поэтому он идёт мимо журнала.
     */
    public <T extends TdApi.Object> T ephemeral(TdApi.Function<T> request) {
        return ask(request);
    }

    /** Ephemeral UI state must not accumulate an offline backlog. */
    public <T extends TdApi.Object> void transientAction(TdApi.Function<T> request) {
        // «печатает…» и «в сети» идут постоянно: без лимита это самый
        // заметный для Telegram след автоматизации
        throttle.allow();
        transientActionNow(request);
    }

    /**
     * Сигналинг живого звонка — не автоматизация, а часть разговора.
     * <p>
     * Через ограничитель его пропускать нельзя: рукопожатие WebRTC шлёт больше
     * двадцати пакетов подряд, и 21-й усыплял бы поток обновлений на секунду
     * ровно в момент установки соединения. Остальные проверки (готовность
     * доставки, отсутствие накопления офлайн-очереди) остаются.
     */
    public void callSignaling(TdApi.Function<TdApi.Ok> request) {
        transientActionNow(request);
    }

    private <T extends TdApi.Object> void transientActionNow(TdApi.Function<T> request) {
        synchronized (delivery) {
            try { delivery.requireReady(); }
            catch (TelegramDelivery.Unavailable ignored) { return; }
            try {
                client.send(request).exceptionally(error -> {
                    log.debug("Telegram did not accept {}: {}", request.getClass().getSimpleName(), error.getMessage());
                    return null;
                });
            } catch (RuntimeException error) {
                log.debug("Telegram could not submit {}: {}", request.getClass().getSimpleName(), error.getMessage());
            }
        }
    }

    /** Ordered, acknowledged UI operations without the deduplication journal for outgoing messages. */
    void confirmUiAction(TdApi.Function<TdApi.Ok> request) {
        CompletableFuture<TdApi.Ok> response;
        // открытие/закрытие чата тоже след автоматизации — под общим лимитом
        throttle.allow();
        synchronized (delivery) {
            // TDLib's open counter is local. Release it even after a connection change.
            if (!(request instanceof TdApi.CloseChat)) delivery.requireReady();
            response = client.send(request);
        }
        String operation = request.getClass().getSimpleName();
        try {
            Await.reply(response, operation, java.time.Duration.ofSeconds(5));
        } catch (RuntimeException error) {
            log.warn("TDLib не подтвердил {}: {}", operation, error.getMessage());
            throw error;
        }
    }

    public void reconcilePending() {
        delivery.reconcile(key -> {
            // после обрыва накопившиеся проверки летят разом: пачка должна
            // придерживаться того же темпа, что и обычные запросы
            throttle.allow();
            return client.send(new TdApi.GetMessage(key.chatId(), key.messageId()));
        }, key -> {
            throttle.allow();
            return client.send(new TdApi.GetStory(key.chatId(), (int) key.messageId(), false));
        });
    }

    public void invalidateChatCache() { chatCache.clear(); }

    /** Свежие данные: непрочитанное и последнее сообщение меняются постоянно. */
    public TdApi.Chat chat(long chatId) {
        TdApi.Chat chat = ask(new TdApi.GetChat(chatId));
        // кэш не должен расти без предела у того, кто состоит в сотнях чатов
        if (chatCache.size() > MAX_CHAT_CACHE) {
            chatCache.clear();
        }
        chatCache.put(chatId, new Cached(chat, System.currentTimeMillis()));
        return chat;
    }

    /**
     * То же, но можно отдать недавний ответ. Для вопросов вроде «заглушён ли чат»
     * пятнадцати секунд давности достаточно, а обращение экономится.
     */
    public TdApi.Chat chatCached(long chatId) {
        Cached cached = chatCache.get(chatId);
        return cached != null && cached.fresh() ? cached.chat() : chat(chatId);
    }

    /**
     * Имя отправителя так, как его видит модель.
     * <p>
     * Свои сообщения помечаются особо — иначе она не отличает свои реплики
     * от чужих. К имени добавляется @username: именно по нему она потом
     * находит человека поиском, чтобы написать первой.
     */
    public String nameOf(long id) {
        if (id == 0) {
            return "";
        }
        if (id == myId) {
            return "You (" + characterName + ")";
        }
        // имена тоже кэшируются навсегда: у активного аккаунта их тысячи.
        // изредка чистим, чтобы память не росла месяцами
        if (nameCache.size() > MAX_NAME_CACHE) {
            nameCache.clear();
            knownBotTypes.clear();
        }
        // сетевой вызов под computeIfAbsent блокировал бы бакет до 30 с:
        // резолвим снаружи, под локом кладём только результат
        String cached = nameCache.get(id);
        if (cached != null) return cached;
        // один и тот же некэшированный id могут спросить несколько потоков
        // разом (перерисовка истории группы после reconnect): сетевой вызов
        // дорого повторять, поэтому дубликаты ждут одного общего резолва
        var inflight = nameInflight.computeIfAbsent(id, key -> CompletableFuture.supplyAsync(() -> resolveName(key)));
        String resolved;
        try {
            resolved = inflight.join();
        } finally {
            nameInflight.remove(id, inflight);
        }
        // пустой результат — временный сбой сети/резолва: не кэшируем, чтобы
        // следующий вызов повторил попытку, а не прилипил пустоту навсегда
        if (!resolved.isBlank()) {
            nameCache.put(id, resolved);
        }
        return resolved;
    }

    private final java.util.concurrent.ConcurrentHashMap<Long, CompletableFuture<String>> nameInflight =
            new java.util.concurrent.ConcurrentHashMap<>();

    private String resolveName(long key) {
        try {
            TdApi.User user = ask(new TdApi.GetUser(key));
            if (user.type != null) {
                knownBotTypes.put(key, user.type instanceof TdApi.UserTypeBot);
            }
            // конкатенация null даёт строку «null»: у пользователя без фамилии
            // (или без имени — бывает у удалённых и скрытых) она видела бы
            // собеседника по имени «null», и это уходило бы в контекст
            String name = ((user.firstName == null ? "" : user.firstName) + " "
                    + (user.lastName == null ? "" : user.lastName)).strip();
            String username = usernameOf(user);
            if (!username.isEmpty()) {
                name = name.isEmpty() ? "@" + username : name + " (@" + username + ")";
            }
            // имя человек задаёт себе сам, значит там может оказаться что угодно
            return ru.rainedev.raine.phone.ControlMarkers.attr(name);
        } catch (RuntimeException userLookupFailed) {
            try {
                return ru.rainedev.raine.phone.ControlMarkers.attr(chat(key).title);
            } catch (RuntimeException e) {
                log.debug("Не удалось определить имя для id {}", key);
                return "";
            }
        }
    }

    /** Only a positive TDLib bot type is evidence; unavailable data stays unknown. */
    public boolean isKnownTelegramBot(long userId) {
        return Boolean.TRUE.equals(knownBotTypes.get(userId));
    }

    private static String usernameOf(TdApi.User user) {
        if (user.usernames == null || user.usernames.activeUsernames == null
                || user.usernames.activeUsernames.length == 0) {
            return "";
        }
        // элементы массивов TDLib бывают null: обращение к .isEmpty() на таком
        // роняло резолв имени, а вместе с ним и весь разбор сообщения
        String first = user.usernames.activeUsernames[0];
        return first == null ? "" : first;
    }

    /** История чата от старых к новым — в порядке чтения. */
    public List<TdApi.Message> history(long chatId, int limit) {
        return collectHistory(limit, (from, size) ->
                ask(new TdApi.GetChatHistory(chatId, from, 0, size, false)).messages);
    }

    /** Недавняя прочитанная переписка именно с собеседником, из локальной базы TDLib. */
    public List<TdApi.Message> recentPrivateExchange(long userId) {
        if (userId <= 0 || userId == myId) return List.of();
        var budget = java.time.Duration.ofMillis(350);
        try {
            // звонок не повод обходить ограничитель: два запроса подряд на
            // каждый звонок — такой же след автоматизации, как и всё прочее
            throttle.allow();
            TdApi.Chat chat = Await.reply(client.send(new TdApi.GetChat(userId)), "GetChat", budget);
            if (chat == null || chat.hasProtectedContent
                    || !(chat.type instanceof TdApi.ChatTypePrivate direct) || direct.userId != userId) {
                return List.of();
            }
            var request = new TdApi.GetChatHistory(chat.id, 0, 0, 12, true);
            throttle.allow();
            TdApi.Messages found = Await.reply(client.send(request), "GetChatHistory", budget);
            if (found == null || found.messages == null) return List.of();

            long since = java.time.Instant.now().minus(java.time.Duration.ofDays(1)).getEpochSecond();
            return java.util.Arrays.stream(found.messages)
                    .filter(message -> message != null && message.chatId == chat.id && message.date >= since)
                    .filter(message -> message.isOutgoing || message.id <= chat.lastReadInboxMessageId)
                    .filter(message -> message.sendingState == null && message.schedulingState == null
                            && message.forwardInfo == null && message.selfDestructType == null)
                    .filter(message -> message.content instanceof TdApi.MessageText text && text.text != null
                            && text.text.text != null && !text.text.text.isBlank())
                    .limit(6)
                    .sorted(java.util.Comparator.comparingLong(message -> message.id))
                    .toList();
        } catch (RuntimeException e) {
            log.debug("Локальная переписка для звонка недоступна: {}", e.getMessage());
            return List.of();
        }
    }

    /** Страница старше заданного сообщения — «полистать вверх» как пальцем. */
    public java.util.List<TdApi.Message> historyBefore(long chatId, long beforeMessageId, int limit) {
        // TDLib может включить в первую страницу и сам курсор (когда он —
        // последнее сообщение чата): «старше заданного» его не содержит.
        // Поэтому просим на одно больше: иначе курсор съедал место страницы,
        // и при limit=1 листание вверх отвечало «старше ничего нет»
        List<TdApi.Message> older = collectHistory(limit + 1, (from, size) ->
                ask(new TdApi.GetChatHistory(chatId, from == 0 ? beforeMessageId : from, 0, size, false)).messages);
        older.removeIf(message -> message.id >= beforeMessageId);
        // курсора в странице не было — лишнее отдавать незачем: оставляем
        // ближайшие к нему (в конце списка, история идёт от старых к новым)
        if (older.size() > limit) {
            return new ArrayList<>(older.subList(older.size() - limit, older.size()));
        }
        return older;
    }

    static List<TdApi.Message> collectHistory(int limit,
            java.util.function.BiFunction<Long, Integer, TdApi.Message[]> fetch) {
        List<TdApi.Message> collected = new ArrayList<>();
        long fromMessageId = 0;
        while (collected.size() < limit) {
            // A page can include the cursor itself, including when it is the last message.
            TdApi.Message[] page = fetch.apply(fromMessageId, Math.min(50, Math.max(2, limit)));
            if (page == null || page.length == 0) break;
            long next = fromMessageId;
            for (TdApi.Message message : page) {
                if (message == null || (next != 0 && message.id >= next)) continue;
                collected.add(message);
                next = message.id;
                if (collected.size() == limit) break;
            }
            if (next == fromMessageId) break;
            fromMessageId = next;
        }
        java.util.Collections.reverse(collected);
        return collected;
    }

    /** Чаты из основного списка, самые свежие первыми. */
    public List<TdApi.Chat> chats(int limit) {
        TdApi.GetChats request = new TdApi.GetChats();
        request.chatList = new TdApi.ChatListMain();
        request.limit = limit;
        TdApi.Chats chats = ask(request);
        List<TdApi.Chat> result = new ArrayList<>();
        // chatIds у TDLib — опциональный массив: null здесь ронял список чатов
        // исключением, а вместе с ним поиск непрочитанного и панель
        if (chats == null || chats.chatIds == null) {
            return result;
        }
        for (long id : chats.chatIds) {
            try {
                result.add(chat(id));
            } catch (RuntimeException e) {
                log.debug("Чат {} недоступен", id);
            }
        }
        return result;
    }

    /**
     * Подгружает список чатов с сервера. Пока он не загружен, поиск по своим
     * чатам возвращает пустоту — TDLib ищет только по тому, что уже известно.
     */
    public void loadChats(int limit) {
        try {
            TdApi.LoadChats request = new TdApi.LoadChats();
            request.chatList = new TdApi.ChatListMain();
            request.limit = limit;
            ask(request);
        } catch (RuntimeException e) {
            // «больше нечего загружать» — обычный ответ, а не ошибка
            log.debug("Список чатов загружен полностью: {}", e.getMessage());
        }
    }

    /**
     * Поиск человека или чата по всем доступным путям сразу: по своим чатам
     * находится только то, с кем уже есть переписка, публичный поиск отдаёт
     * в основном каналы, а человек из контактов, которому ещё не писали,
     * не находится ни там, ни там.
     * <p>
     * Найденное делится надвое, и разница существенная: со «своими» разговор
     * продолжают с того места, где он встал, а к «чужим» приходят с нуля,
     * и это совсем другой разговор.
     *
     * @param mine      те, с кем переписка уже есть, и люди из контактов
     * @param elsewhere публичные чаты и каналы, которые о ней ничего не знают
     */
    public record Found(List<TdApi.Chat> mine, List<TdApi.Chat> elsewhere) {
        public boolean isEmpty() {
            return mine.isEmpty() && elsewhere.isEmpty();
        }
    }

    public Found searchChats(String query, int limit) {
        String bare = query.startsWith("@") ? query.substring(1) : query;
        List<TdApi.Chat> mine = new ArrayList<>();
        List<TdApi.Chat> elsewhere = new ArrayList<>();

        // люди из контактов — даже те, с кем переписки ещё не было
        attempt("контакты", () -> {
            TdApi.SearchContacts request = new TdApi.SearchContacts();
            request.query = bare;
            request.limit = limit;
            long[] ids = ask(request).userIds;
            if (ids != null) {
                for (long userId : ids) {
                    add(mine, privateChat(userId));
                }
            }
        });

        attempt("свои чаты", () -> {
            TdApi.SearchChatsOnServer request = new TdApi.SearchChatsOnServer();
            request.query = bare;
            request.limit = limit;
            long[] ids = ask(request).chatIds;
            if (ids != null) {
                for (long id : ids) {
                    add(mine, chat(id));
                }
            }
        });

        if (query.startsWith("@")) {
            attempt("публичный чат", () -> {
                TdApi.SearchPublicChat request = new TdApi.SearchPublicChat();
                request.username = bare;
                add(elsewhere, ask(request));
            });
        }

        attempt("публичный поиск", () -> {
            TdApi.SearchPublicChats publicSearch = new TdApi.SearchPublicChats();
            publicSearch.query = bare;
            long[] ids = ask(publicSearch).chatIds;
            if (ids != null) {
                for (long id : ids) {
                    add(elsewhere, chat(id));
                }
            }
        });

        // то, что уже нашлось среди своих, во второй список не попадает
        java.util.Set<Long> known = mine.stream().map(chat -> chat.id).collect(java.util.stream.Collectors.toSet());
        elsewhere.removeIf(chat -> known.contains(chat.id));

        return new Found(trim(mine, limit), trim(elsewhere, limit));
    }

    private static List<TdApi.Chat> trim(List<TdApi.Chat> chats, int limit) {
        return chats.size() > limit ? chats.subList(0, limit) : chats;
    }

    /**
     * Какие реакции Telegram примет для этого сообщения — его же словами.
     * <p>
     * Форму эмодзи угадывать нельзя: одни хранятся с невидимым вариационным
     * селектором, другие без, и набор отличается от чата к чату. Проще спросить.
     */
    public record ReactionOptions(boolean premium, boolean allowsAnyCustom, boolean unavailable,
                                  List<String> plain, List<Long> custom) {
        public boolean allowsCustom(long id) {
            return !unavailable && premium && (allowsAnyCustom || custom.contains(id));
        }

        public Optional<String> plainMatch(String emoji) {
            if (unavailable) return Optional.empty();
            // Premium отвечает кастомной реакцией (на то и список custom);
            // обычный эмодзи для неё — запасной путь, когда кастомных на
            // сообщении нет вовсе: иначе на таких сообщениях Premium-аккаунт
            // не смог бы отреагировать никогда
            if (premium && (allowsAnyCustom || !custom.isEmpty())) return Optional.empty();
            return plain.stream().filter(e -> normalizeEmoji(e).equals(normalizeEmoji(emoji))).findFirst();
        }

        public Optional<String> select(String requested) {
            if (!requested.startsWith("custom:")) return plainMatch(requested);
            long id = CustomEmoji.id(requested.substring(7));
            return allowsCustom(id) ? Optional.of("custom:" + id) : Optional.empty();
        }
    }

    public ReactionOptions reactionOptions(long chatId, long messageId) {
        boolean subscribed = premiumStatus();
        return reactionOptions(ask(new TdApi.GetMessageAvailableReactions(chatId, messageId, 8)), subscribed);
    }

    static ReactionOptions reactionOptions(TdApi.AvailableReactions raw, boolean subscribed) {
        var plain = new java.util.LinkedHashSet<String>();
        var custom = new java.util.LinkedHashSet<Long>();
        boolean unavailable = raw.unavailabilityReason != null || raw.areTags;
        if (!unavailable) {
            for (TdApi.AvailableReaction[] row : new TdApi.AvailableReaction[][] {
                    raw.topReactions, raw.recentReactions, raw.popularReactions}) {
                if (row == null) continue;
                for (TdApi.AvailableReaction item : row) {
                    if (item == null || (item.needsPremium && !subscribed)) continue;
                    if (item.type instanceof TdApi.ReactionTypeEmoji emoji && emoji.emoji != null && !emoji.emoji.isBlank()) {
                        plain.add(emoji.emoji);
                    }
                    if (subscribed && item.type instanceof TdApi.ReactionTypeCustomEmoji emoji && emoji.customEmojiId > 0) {
                        custom.add(emoji.customEmojiId);
                    }
                }
            }
        }
        return new ReactionOptions(subscribed, raw.allowCustomEmoji && subscribed, unavailable,
                List.copyOf(plain), List.copyOf(custom));
    }

    public List<EmojiChoice> searchCustomEmojis(String query, int limit) {
        String q = query.strip();
        if (q.isEmpty()) return List.of();
        TdApi.SearchStickers request = new TdApi.SearchStickers();
        request.stickerType = new TdApi.StickerTypeCustomEmoji();
        boolean keyword = q.codePoints().anyMatch(Character::isLetterOrDigit) && !q.contains("\u20e3");
        request.inputLanguageCodes = new String[] {"ru", "en"};
        request.emojis = q;
        request.query = "";
        if (keyword) {
            var related = ask(new TdApi.GetKeywordEmojis(q, request.inputLanguageCodes)).emojis;
            request.emojis = related == null ? "" : java.util.Arrays.stream(related)
                    .filter(emoji -> emoji != null && !emoji.isBlank()).distinct().limit(8)
                    .collect(java.util.stream.Collectors.joining(" "));
            if (request.emojis.isEmpty()) request.query = q;
        }
        request.limit = Math.clamp(limit, 1, 50);
        var choices = emojiChoices(ask(request)).stream().limit(request.limit).toList();
        rememberEmojiBases(choices);
        return choices;
    }

    static List<EmojiChoice> emojiChoices(TdApi.Stickers stickers) {
        var choices = new java.util.LinkedHashMap<Long, EmojiChoice>();
        if (stickers.stickers != null) for (TdApi.Sticker sticker : stickers.stickers) {
            if (sticker != null && sticker.fullType instanceof TdApi.StickerFullTypeCustomEmoji custom
                    && custom.customEmojiId > 0 && sticker.emoji != null && !sticker.emoji.isBlank()) {
                choices.putIfAbsent(custom.customEmojiId, new EmojiChoice(custom.customEmojiId, sticker.emoji));
            }
        }
        return List.copyOf(choices.values());
    }

    public List<EmojiChoice> customEmojis(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        var choices = emojiChoices(ask(new TdApi.GetCustomEmojiStickers(ids.stream().mapToLong(Long::longValue).toArray())));
        rememberEmojiBases(choices);
        return choices;
    }

    private void rememberEmojiBases(List<EmojiChoice> choices) {
        for (EmojiChoice emoji : choices) emojiBases.get(emoji.id(), ignored -> emoji.emoji());
    }

    public boolean knownCustomEmoji(long id) {
        return emojiBases.get(id, ignored -> null) != null || !customEmojis(List.of(id)).isEmpty();
    }

    public TdApi.FormattedText formattedText(String text) {
        var ids = CustomEmoji.ids(text);
        if (ids.isEmpty()) return new TdApi.FormattedText(text, new TdApi.TextEntity[0]);
        if (ids.size() > 200) throw new IllegalArgumentException("Use at most 200 distinct custom emojis.");
        if (!premiumStatus()) throw new IllegalArgumentException("Custom emoji requires Telegram Premium in this tool.");
        var missing = new ArrayList<Long>();
        Map<Long, String> bases = new java.util.HashMap<>();
        for (Long id : ids) {
            String base = emojiBases.get(id, ignored -> null);
            if (base == null) missing.add(id);
            else bases.put(id, base);
        }
        for (EmojiChoice emoji : customEmojis(missing)) {
            bases.put(emoji.id(), emoji.emoji());
        }
        return CustomEmoji.format(text, bases);
    }

    /** Ignore selectors for comparison only; send the spelling returned by Telegram.
     *  Нормализация одна на проект (tools/Emoji), чтобы две реализации не разошлись. */
    private static String normalizeEmoji(String emoji) {
        return ru.rainedev.raine.tools.Emoji.normalize(emoji);
    }

    /**
     * Ставит реакцию: обычную эмодзи или премиум (custom emoji).
     * Для custom emoji передаётся строка "custom:<id>".
     */
    public void reactWith(long chatId, long messageId, String reaction) {
        perform(reactionRequest(chatId, messageId, reaction));
    }

    static TdApi.AddMessageReaction reactionRequest(long chatId, long messageId, String reaction) {
        TdApi.ReactionType type;
        if (reaction.startsWith("custom:")) {
            type = new TdApi.ReactionTypeCustomEmoji(CustomEmoji.id(reaction.substring(7)));
        } else {
            type = new TdApi.ReactionTypeEmoji(reaction);
        }
        TdApi.AddMessageReaction request = new TdApi.AddMessageReaction();
        request.chatId = chatId;
        request.messageId = messageId;
        request.reactionType = type;
        request.updateRecentReactions = true;
        return request;
    }

    /**
     * Скачивает файл и отдаёт путь к нему. TDLib кладёт файлы к себе в каталог
     * сессии и переиспользует уже скачанное.
     */
    public Optional<java.nio.file.Path> download(int fileId) {
        return download(fileId, java.time.Duration.ofMinutes(10));
    }

    /** Размер файла до скачивания; -1 — не удалось узнать (тогда решает вызывающий). */
    public long fileSize(int fileId) {
        try {
            TdApi.File file = ask(new TdApi.GetFile(fileId));
            return Math.max(file.size, file.expectedSize);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    public Optional<java.nio.file.Path> download(int fileId, java.time.Duration timeout) {
        try {
            TdApi.DownloadFile request = new TdApi.DownloadFile();
            request.fileId = fileId;
            request.priority = 16;
            request.synchronous = true;   // ждём готовности, а не подписываемся на обновления
            // большое видео качается дольше общего лимита в 30 секунд
            TdApi.File file = Await.reply(throttled().send(request), "DownloadFile", timeout);
            // synchronous=true отдаёт File и при ошибке/отмене: путь к
            // частичному файлу непустой. Без флага получили бы обрезанное
            // вложение, которое выглядит как настоящее.
            if (file.local == null || !file.local.isDownloadingCompleted
                    || file.local.path == null || file.local.path.isEmpty()) {
                return Optional.empty();
            }
            java.nio.file.Path path = java.nio.file.Path.of(file.local.path);
            return java.nio.file.Files.exists(path) ? Optional.of(path) : Optional.empty();
        } catch (RuntimeException e) {
            log.debug("Не удалось скачать файл {}: {}", fileId, e.getMessage());
            return Optional.empty();
        }
    }

    /** Fetch the photo attached to the currently authorized profile, not its photo history. */
    public Optional<java.nio.file.Path> currentProfilePhoto() {
        TdApi.User me = Await.reply(throttled().send(new TdApi.GetMe()), "GetMe", java.time.Duration.ofSeconds(5));
        if (me.profilePhoto == null) return Optional.empty();
        TdApi.File photo = me.profilePhoto.big != null ? me.profilePhoto.big : me.profilePhoto.small;
        if (photo == null) return Optional.empty();
        if (photo.local != null && photo.local.isDownloadingCompleted && photo.local.path != null
                && !photo.local.path.isBlank()) {
            var path = java.nio.file.Path.of(photo.local.path);
            if (java.nio.file.Files.isRegularFile(path)) return Optional.of(path);
        }
        return Optional.of(download(photo.id, java.time.Duration.ofSeconds(5))
                .orElseThrow(() -> new IllegalStateException("Current profile photo is not available yet")));
    }

    /**
     * Распознаёт речь силами Telegram Premium — без внешних сервисов и оплаты
     * за минуты. Результат приходит не сразу, поэтому ждём его опросом.
     */
    public Optional<String> recognizeSpeech(long chatId, long messageId) {
        Optional<String> cached;
        try {
            cached = message(chatId, messageId).flatMap(Telegram::transcriptOf);
        } catch (RuntimeException e) {
            // 429/5xx при первом же чтении не должны ронять рендер сообщения:
            // расшифровки просто нет
            log.debug("Расшифровка {} недоступна: {}", messageId, e.getMessage());
            return Optional.empty();
        }
        if (cached.isPresent()) {
            return cached;
        }
        if (!isPremium()) {
            return Optional.empty();
        }
        try {
            TdApi.RecognizeSpeech request = new TdApi.RecognizeSpeech();
            request.chatId = chatId;
            request.messageId = messageId;
            ask(request);
        } catch (RuntimeException e) {
            log.debug("Распознавание не запустилось: {}", e.getMessage());
            return Optional.empty();
        }

        for (int waited = 0; waited < RECOGNITION_TIMEOUT_TICKS; waited++) {
            try {
                Thread.sleep(RECOGNITION_TICK);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
            // кэш сообщений живёт дольше тика: без сброса первый опрос
            // возвращал бы старое сообщение без расшифровки
            forgetMessage(chatId, messageId);
            Optional<String> ready;
            try {
                ready = message(chatId, messageId).flatMap(Telegram::transcriptOf);
            } catch (RuntimeException e) {
                // опрос — тоже сетевой запрос; его сбой не должен вылетать
                // из метода, обещающего Optional
                log.debug("Опрос расшифровки {} не удался: {}", messageId, e.getMessage());
                return Optional.empty();
            }
            if (ready.isPresent()) {
                return ready;
            }
        }
        log.debug("Распознавание речи не успело за отведённое время");
        return Optional.empty();
    }

    /**
     * Премиум есть или нет — но только если удалось спросить.
     * <p>
     * Пусто — значит «неизвестно»: сеть недоступна или запрос не прошёл.
     * Раньше {@link #isPremium()} глотал такую ошибку и возвращал false, и
     * «нет связи» не отличалось от «подписка кончилась». Для инструментов,
     * которые просто не сработают, это было терпимо; но когда она говорит о
     * себе человеку («у меня премиум ещё есть?»), ответ «нет» должен значить
     * ровно «нет», а не «я не смогла посмотреть».
     */
    public Optional<Boolean> premiumIfKnown() {
        try {
            return Optional.of(premiumStatus());
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public boolean isPremium() {
        try { return premiumStatus(); }
        catch (RuntimeException e) { return false; }
    }

    public boolean premiumStatus() {
        return premium.get(myId, id -> ask(new TdApi.GetUser(id)).isPremium);
    }

    /**
     * Снимок собственного аккаунта: то, что меняется не по её воле и о чём
     * человек может спросить в любой момент.
     * <p>
     * Зачем: подписка кончается ночью, кто-то заходит с другого устройства,
     * аватарку снимают — и она должна знать это сама, а не выдумывать ответ.
     * Раньше этих данных не было в её контексте вообще: спросили про премиум —
     * ответила «на месте», потому что проверка жила только внутри отдельных
     * инструментов.
     * <p>
     * Каждое поле добывается отдельно: недоступное остаётся {@code null}
     * («неизвестно»), а не превращается в ложное «нет».
     */
    public record Account(String name, String username, Boolean premium,
                          Boolean hasPhoto, Integer activeSessions, Integer blocked) {}

    private volatile Account accountCache;
    private volatile long accountCachedAt;
    /** Дорого: сессии и блок-лист — отдельные запросы. Пяти минут хватает. */
    private static final long ACCOUNT_CACHE_MILLIS = 5 * 60_000L;

    public Account account() {
        long now = System.currentTimeMillis();
        Account cached = accountCache;
        if (cached != null && now - accountCachedAt < ACCOUNT_CACHE_MILLIS) {
            return cached;
        }
        String name = null;
        String username = null;
        Boolean premium = null;
        Boolean hasPhoto = null;
        Integer sessions = null;
        Integer blocked = null;
        try {
            TdApi.User me = ask(new TdApi.GetUser(myId));
            if (me != null) {
                String first = me.firstName == null ? "" : me.firstName;
                String last = me.lastName == null ? "" : me.lastName;
                name = (first + " " + last).strip();
                username = usernameOf(me);
                premium = me.isPremium;
                hasPhoto = me.profilePhoto != null;
            }
        } catch (RuntimeException e) {
            log.debug("Свой профиль недоступен: {}", e.getMessage());
        }
        try {
            TdApi.Sessions list = ask(new TdApi.GetActiveSessions());
            sessions = list == null || list.sessions == null ? 0 : list.sessions.length;
        } catch (RuntimeException e) {
            log.debug("Активные сеансы недоступны: {}", e.getMessage());
        }
        try {
            TdApi.MessageSenders list = ask(new TdApi.GetBlockedMessageSenders(
                    new TdApi.BlockListMain(), 0, 1));
            blocked = list == null ? 0 : list.totalCount;
        } catch (RuntimeException e) {
            log.debug("Список заблокированных недоступен: {}", e.getMessage());
        }
        Account fresh = new Account(name, username, premium, hasPhoto, sessions, blocked);
        accountCache = fresh;
        accountCachedAt = now;
        return fresh;
    }

    private static Optional<String> transcriptOf(TdApi.Message message) {
        if (message == null) return Optional.empty();
        TdApi.SpeechRecognitionResult result = switch (message.content) {
            case TdApi.MessageVoiceNote voice -> voice.voiceNote == null ? null : voice.voiceNote.speechRecognitionResult;
            case TdApi.MessageVideoNote video -> video.videoNote == null ? null : video.videoNote.speechRecognitionResult;
            case null, default -> null;
        };
        if (result instanceof TdApi.SpeechRecognitionResultText text && text.text != null && !text.text.isBlank()) {
            return Optional.of(text.text);
        }
        return Optional.empty();
    }

    /** Пусто — аватарки действительно нет; сбой чтения при этом пробрасывается,
     *  чтобы инструмент не сказал «фото нет» вместо «не удалось прочитать». */
    public Optional<TdApi.ChatPhoto> chatPhotoIfKnown(long chatId) {
        TdApi.Chat chat = chat(chatId);
        if (chat.type instanceof TdApi.ChatTypePrivate priv) {
            TdApi.UserFullInfo info = ask(new TdApi.GetUserFullInfo(priv.userId));
            return Optional.ofNullable(info.photo);
        }
        // у групп и каналов полной истории аватарок нет — берём текущую
        if (chat.photo == null) {
            return Optional.empty();
        }
        TdApi.ChatPhoto current = new TdApi.ChatPhoto();
        TdApi.PhotoSize size = new TdApi.PhotoSize();
        size.photo = chat.photo.big;
        current.sizes = new TdApi.PhotoSize[] {size};
        return Optional.of(current);
    }

    /** Полная аватарка чата — та, что открывается по нажатию, а не миниатюра. */
    public Optional<TdApi.ChatPhoto> chatPhoto(long chatId) {
        try {
            return chatPhotoIfKnown(chatId);
        } catch (RuntimeException e) {
            log.debug("Аватарка чата {} недоступна: {}", chatId, e.getMessage());
            return Optional.empty();
        }
    }

    /** Аватарка пользователя по userId (для профилей в отношениях). */
    public Optional<TdApi.ChatPhoto> userPhoto(long userId) {
        try {
            TdApi.UserFullInfo info = ask(new TdApi.GetUserFullInfo(userId));
            return Optional.ofNullable(info.photo);
        } catch (RuntimeException e) {
            log.debug("Аватарка пользователя {} недоступна: {}", userId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Активные истории в её чатах. Отдельного запроса «все чаты со сторис»
     * в этой сборке нет, поэтому перебираем её чаты и спрашиваем по каждому —
     * вызов дорогой, зовут его только когда она реально хочет посмотреть.
     */
    public record StoryRef(long chatId, String title, int storyId) {}

    public List<StoryRef> activeStories(int chatLimit, int storiesPerChat) {
        List<StoryRef> result = new ArrayList<>();
        for (TdApi.Chat chat : chats(chatLimit)) {
            try {
                TdApi.ChatActiveStories active = ask(new TdApi.GetChatActiveStories(chat.id));
                if (active == null || active.stories == null) {
                    continue;
                }
                int taken = 0;
                // TDLib отдаёт истории в порядке возрастания id, то есть
                // старые первыми. Показываем свежие: у автора с десятком
                // активных история вчерашнего дня важнее давно истекающей.
                for (int i = active.stories.length - 1; i >= 0 && taken < storiesPerChat; i--) {
                    TdApi.StoryInfo info = active.stories[i];
                    // элементы массивов TDLib опциональны
                    if (info == null) continue;
                    result.add(new StoryRef(chat.id, chat.title, info.storyId));
                    taken++;
                }
            } catch (RuntimeException e) {
                // у большинства чатов историй нет — это норма, а не ошибка
                log.debug("Истории чата {} недоступны", chat.title);
            }
        }
        return result;
    }

    /** Личный чат с пользователем. Объект создаётся локально, человек ничего не узнает. */
    public TdApi.Chat privateChat(long userId) {
        TdApi.CreatePrivateChat request = new TdApi.CreatePrivateChat();
        request.userId = userId;
        return ask(request);
    }

    /**
     * Может ли она публиковать посты в канале. Нужно, чтобы в собственном
     * канале был доступен инструмент отправки, а в чужих — не было: попытка
     * отправить в чужой канал без прав всё равно упадёт, но позже и менее
     * понятно.
     */
    public boolean canPostMessages(long chatId) {
        try {
            TdApi.GetChatMember request = new TdApi.GetChatMember();
            request.chatId = chatId;
            request.memberId = new TdApi.MessageSenderUser(myId);
            TdApi.ChatMember member = ask(request);
            if (member.status instanceof TdApi.ChatMemberStatusCreator) {
                return true;
            }
            if (member.status instanceof TdApi.ChatMemberStatusAdministrator admin) {
                return admin.rights != null && admin.rights.canPostMessages;
            }
            return false;
        } catch (RuntimeException e) {
            log.debug("Не удалось проверить права постинга в чате {}: {}", chatId, e.getMessage());
            return false;
        }
    }

    /**
     * Куда писать комментарий под постом канала и к какому сообщению отвечать.
     * <p>
     * Комментарии к постам живут в привязанной к каналу группе обсуждения: сам
     * пост туда автоматически пересылается, и реплика в ответ на эту пересылку
     * появляется под постом как комментарий. {@link TdApi.GetMessageThread}
     * возвращает и чат обсуждения, и сообщение-ветку, к которому надо отвечать.
     *
     * @return чат группы обсуждения и id сообщения-ветки; пусто, если у поста
     *         нет группы обсуждения (комментарии в канале выключены)
     */
    public Optional<DiscussionTarget> discussionFor(long channelChatId, long messageId) {
        try {
            TdApi.MessageThreadInfo info = ask(new TdApi.GetMessageThread(channelChatId, messageId));
            if (info == null || info.chatId == 0 || info.messageThreadId == 0) {
                return Optional.empty();
            }
            return Optional.of(new DiscussionTarget(info.chatId, info.messageThreadId));
        } catch (RuntimeException e) {
            // у поста без группы обсуждения ветки нет — это норма, а не ошибка
            log.debug("Обсуждение поста {} в канале {} не найдено: {}",
                    messageId, channelChatId, e.getMessage());
            return Optional.empty();
        }
    }

    /** Привязанная к каналу группа обсуждения: куда и к чему писать комментарий. */
    public record DiscussionTarget(long chatId, long messageThreadId) {}

    /** Может ли публиковать истории — это право Telegram Premium. */
    public boolean canPostStories(long chatId) {
        if (!isPremium()) {
            return false;
        }
        try {
            TdApi.GetChatMember request = new TdApi.GetChatMember();
            request.chatId = chatId;
            request.memberId = new TdApi.MessageSenderUser(myId);
            TdApi.ChatMember member = ask(request);
            if (member.status instanceof TdApi.ChatMemberStatusCreator) {
                return true;
            }
            if (member.status instanceof TdApi.ChatMemberStatusAdministrator admin) {
                return admin.rights != null && admin.rights.canPostStories;
            }
            return false;
        } catch (RuntimeException e) {
            log.debug("Не удалось проверить права на истории в чате {}: {}", chatId, e.getMessage());
            return false;
        }
    }

    /**
     * Публикует историю от её имени. Для своих историй Telegram требует
     * идентификатор чата «Избранное», то есть личный чат с собой.
     * <p>
     * Период жизни истории — сутки: меньше ставить не хочется, больше
     * без Telegram Premium нельзя.
     */
    public long postStory(java.nio.file.Path photoPath, String caption) {
        TdApi.Chat saved = privateChat(myId);
        // подпись готовим ДО prepare: невалидный caption не оставил бы
        // временный файл после себя
        TdApi.FormattedText text = formattedText(caption == null ? "" : caption);
        // истории вертикальные: фото не 9:16 клиент растянет на весь экран,
        // поэтому вписываем кадр и заливаем пустые края чёрным
        StoryImage.Prepared prepared = StoryImage.prepare(photoPath);
        try {
            TdApi.PostStory request = new TdApi.PostStory();
            request.chatId = saved.id;
            TdApi.InputStoryContentPhoto content = new TdApi.InputStoryContentPhoto();
            content.photo = new TdApi.InputFileLocal(prepared.path().toAbsolutePath().toString());
            content.addedStickerFileIds = new int[0];
            request.content = content;
            request.areas = new TdApi.InputStoryAreas(new TdApi.InputStoryArea[0]);
            request.caption = text;
            request.privacySettings = storyPrivacy();
            request.albumIds = new int[0];
            request.activePeriod = 86400;
            request.fromStoryFullId = null;
            request.isPostedToChatPage = true;
            request.protectContent = false;
            long storyId = perform(request).id;
            // временный файл убираем только после подтверждения: при
            // неопределённом исходе (Unavailable) TDLib может ещё выгружать
            // его на сервер
            if (prepared.temporary()) StoryImage.delete(prepared.path());
            return storyId;
        } catch (TelegramDelivery.Unavailable e) {
            // UNKNOWN/PENDING — TDLib может ещё выгружать, файл не трогаем.
            // FAILED/«уже отправлено» — исход известен, временный файл не нужен.
            if (e.definitive() && prepared.temporary()) StoryImage.delete(prepared.path());
            throw e;
        } catch (RuntimeException e) {
            // отправка точно сорвалась — TDLib не станет выгружать файл,
            // а процесс живёт днями
            if (prepared.temporary()) StoryImage.delete(prepared.path());
            throw e;
        }
    }

    /**
     * Публикует видеоисторию — например, красивый эдит. Отличается
     * от фотоистории только содержимым: {@link TdApi.InputStoryContentVideo}
     * вместо фото. Обложку берёт с первого кадра; длительность берётся из
     * подготовленного файла (StoryVideo обрезает его до лимита Telegram в 60 с).
     */
    public long postVideoStory(java.nio.file.Path videoPath, String caption) {
        TdApi.Chat saved = privateChat(myId);
        // подпись до prepare — как у фотоистории
        TdApi.FormattedText text = formattedText(caption == null ? "" : caption);
        StoryVideo.Prepared prepared = StoryVideo.prepare(videoPath);
        try {
            TdApi.PostStory request = new TdApi.PostStory();
            request.chatId = saved.id;
            TdApi.InputStoryContentVideo content = new TdApi.InputStoryContentVideo();
            content.video = new TdApi.InputFileLocal(prepared.path().toAbsolutePath().toString());
            content.duration = prepared.duration();
            content.addedStickerFileIds = new int[0];
            content.coverFrameTimestamp = 0.0;
            content.isAnimation = false;
            request.content = content;
            request.areas = new TdApi.InputStoryAreas(new TdApi.InputStoryArea[0]);
            request.caption = text;
            request.privacySettings = storyPrivacy();
            request.albumIds = new int[0];
            request.activePeriod = 86400;
            request.fromStoryFullId = null;
            request.isPostedToChatPage = true;
            request.protectContent = false;
            long storyId = perform(request).id;
            StoryVideo.delete(prepared.path());
            return storyId;
        } catch (TelegramDelivery.Unavailable e) {
            // FAILED/«уже отправлено» — файл больше не нужен; UNKNOWN/PENDING
            // может ещё выгружаться
            if (e.definitive()) StoryVideo.delete(prepared.path());
            throw e;
        } catch (RuntimeException e) {
            // отправка точно сорвалась — файл больше никому не нужен
            StoryVideo.delete(prepared.path());
            throw e;
        }
    }

    /** Приватность будущих историй: everyone по умолчанию, меняется #set_story_privacy. */
    private volatile TdApi.StoryPrivacySettings storyPrivacy =
            new TdApi.StoryPrivacySettingsEveryone(new long[0]);

    public TdApi.StoryPrivacySettings storyPrivacy() {
        return copyPrivacy(storyPrivacy);
    }

    public void storyPrivacy(TdApi.StoryPrivacySettings settings) {
        if (settings != null) storyPrivacy = copyPrivacy(settings);
    }

    // Объекты TDLib изменяемы. Храним отдельный снимок, а каждому запросу
    // выдаём свой, чтобы чтение не могло затереть параллельную смену аудитории.
    private static TdApi.StoryPrivacySettings copyPrivacy(TdApi.StoryPrivacySettings settings) {
        return switch (settings) {
            case TdApi.StoryPrivacySettingsEveryone all ->
                    new TdApi.StoryPrivacySettingsEveryone(copyIds(all.exceptUserIds));
            case TdApi.StoryPrivacySettingsContacts contacts ->
                    new TdApi.StoryPrivacySettingsContacts(copyIds(contacts.exceptUserIds));
            case TdApi.StoryPrivacySettingsSelectedUsers selected ->
                    new TdApi.StoryPrivacySettingsSelectedUsers(copyIds(selected.userIds));
            case TdApi.StoryPrivacySettingsCloseFriends ignored ->
                    new TdApi.StoryPrivacySettingsCloseFriends();
            default -> throw new IllegalArgumentException("Unknown story privacy settings");
        };
    }

    private static long[] copyIds(long[] ids) {
        return ids == null ? new long[0] : ids.clone();
    }

    /** Закреплён ли чат — закрепляют то, что важно, и это стоит замечать. */
    public boolean isPinned(long chatId) {
        try {
            TdApi.Chat chat = chatCached(chatId);
            if (chat.positions == null) {
                return false;
            }
            for (TdApi.ChatPosition position : chat.positions) {
                if (position.isPinned) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Заглушён ли чат — по этому видно, насколько он для неё важен. */
    public boolean isMuted(long chatId) {
        try {
            TdApi.Chat chat = chatCached(chatId);
            return chat.notificationSettings != null && chat.notificationSettings.muteFor > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }



    /** Записан ли человек в контакты — от этого зависит, позволено ли с ним говорить. */
    public boolean isContact(long userId) {
        try {
            return ask(new TdApi.GetUser(userId)).isContact;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Является ли пользователь ботом. */
    public boolean isBot(long userId) {
        try {
            TdApi.User user = ask(new TdApi.GetUser(userId));
            if (user == null) return false;
            // проверяем через type: UserTypeBot означает бот
            if (user.type != null) {
                boolean bot = user.type instanceof TdApi.UserTypeBot;
                knownBotTypes.put(userId, bot);
                return bot;
            }
            // fallback: username заканчивается на bot
            if (user.usernames != null && user.usernames.activeUsernames != null) {
                for (String un : user.usernames.activeUsernames) {
                    if (un != null && un.toLowerCase(java.util.Locale.ROOT).endsWith("bot")) {
                        return true;
                    }
                }
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Является ли это пользовательским аккаунтом (не бот, не канал). */
    public boolean isRealUser(long userId) {
        try {
            TdApi.User user = ask(new TdApi.GetUser(userId));
            if (user == null) return false;
            if (user.type != null) {
                boolean bot = user.type instanceof TdApi.UserTypeBot;
                knownBotTypes.put(userId, bot);
                return !bot && !(user.type instanceof TdApi.UserTypeDeleted);
            }
            // username заканчивается на bot
            if (user.usernames != null && user.usernames.activeUsernames != null) {
                for (String un : user.usernames.activeUsernames) {
                    if (un != null && un.toLowerCase(java.util.Locale.ROOT).endsWith("bot")) {
                        return false;
                    }
                }
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Ищет публичный чат или канал по юзернейму (@name). Возвращает chatId
     * или пусто, если не нашлось.
     */
    public java.util.Optional<Long> searchPublicChat(String username) {
        if (username == null || username.isBlank()) {
            return java.util.Optional.empty();
        }
        String clean = username.strip().replaceFirst("^@", "");
        try {
            TdApi.Chat chat = ask(new TdApi.SearchPublicChat(clean));
            return chat == null ? java.util.Optional.empty() : java.util.Optional.of(chat.id);
        } catch (RuntimeException e) {
            // «Не найден» — это только 4xx от Telegram. Сетевой таймаут или
            // 5xx, превращённые в пустой Optional, заставляли модель говорить
            // «такого канала нет» как факт. Такой отказ должен дойти наверх.
            if (e instanceof it.tdlight.client.TelegramError api
                    && api.getErrorCode() >= 400 && api.getErrorCode() < 500
                    && api.getErrorCode() != 420 && api.getErrorCode() != 429) {
                log.debug("Публичный чат @{} не найден: {}", clean, e.getMessage());
                return java.util.Optional.empty();
            }
            throw e;
        }
    }

    /**
     * Чем закончилась попытка вступить в чат. Telegram отвечает по-разному:
     * «зашла», «заявка отправлена и ждёт одобрения», «отказали». Говорить
     * «подписалась», когда на самом деле заявка висит, — врать ей.
     */
    public record JoinOutcome(boolean joined, String description) {
        static JoinOutcome of(TdApi.ChatJoinResult result) {
            if (result instanceof TdApi.ChatJoinResultSuccess) {
                return new JoinOutcome(true, "joined");
            }
            if (result instanceof TdApi.ChatJoinResultRequestSent) {
                return new JoinOutcome(false, "the request was sent and is waiting for approval");
            }
            if (result instanceof TdApi.ChatJoinResultDeclined) {
                return new JoinOutcome(false, "the admins declined the request");
            }
            if (result instanceof TdApi.ChatJoinResultGuardBotApprovalRequired) {
                return new JoinOutcome(false, "this chat needs approval from a guard bot");
            }
            return new JoinOutcome(false, "Telegram didn't confirm the join");
        }
    }

    /**
     * Вступление в чат по id с подробным результатом. Работает для публичных
     * каналов и групп с открытым доступом; для приватных нужна ссылка-приглашение.
     */
    public JoinOutcome joinChatDetailed(long chatId) {
        try {
            JoinOutcome outcome = JoinOutcome.of(perform(new TdApi.JoinChat(chatId)));
            log.info("Вступление в чат {}: {}", chatId, outcome.description());
            return outcome;
        } catch (TelegramDelivery.Unavailable offline) {
            return joinOutcome(offline, "join");
        } catch (RuntimeException e) {
            log.debug("Не удалось вступить в чат {}: {}", chatId, e.getMessage());
            return new JoinOutcome(false, "Telegram refused: " + (e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /**
     * Таймаут журнала не всегда значит «не вступила»: если исход уже
     * подтверждён (CONFIRMED), сервер принял JoinChat, и говорить «Telegram
     * недоступен» — прямая ложь. FAILED — наоборот, отказ.
     */
    private static JoinOutcome joinOutcome(TelegramDelivery.Unavailable offline, String what) {
        String message = offline.getMessage() == null ? "" : offline.getMessage();
        if (offline.definitive() && message.contains("action CONFIRMED")) {
            return new JoinOutcome(true, what + " was accepted by Telegram");
        }
        if (offline.definitive()) {
            return new JoinOutcome(false, "Telegram refused the " + what + ": " + message);
        }
        return new JoinOutcome(false, "Telegram is unreachable right now");
    }

    /**
     * Вступление по ссылке {@code t.me/...} — публичный ник или приглашение
     * {@code t.me/+abc}. Именно такие ссылки авторы оставляют в bio.
     */
    public JoinOutcome joinByLink(String link) {
        String url = normalizeTelegramLink(link);
        if (url.isEmpty()) {
            return new JoinOutcome(false, "that doesn't look like a Telegram link");
        }
        boolean invite = url.contains("/+") || url.contains("/joinchat/");
        if (invite) {
            try {
                JoinOutcome outcome = JoinOutcome.of(perform(new TdApi.JoinChatByInviteLink(url)));
                log.info("Вступление по приглашению {}: {}", maskInvite(url), outcome.description());
                return outcome;
            } catch (TelegramDelivery.Unavailable offline) {
                return joinOutcome(offline, "invite");
            } catch (RuntimeException e) {
                log.debug("Приглашение {} не сработало: {}", url, e.getMessage());
                return new JoinOutcome(false, "the invite link didn't work (it may have expired)");
            }
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("t\\.me/([A-Za-z][A-Za-z0-9_]{3,})").matcher(url);
        if (!m.find()) {
            return new JoinOutcome(false, "that doesn't look like a Telegram link");
        }
        java.util.Optional<Long> chatId = searchPublicChat(m.group(1));
        if (chatId.isEmpty()) {
            return new JoinOutcome(false, "there's no public chat @" + m.group(1) + " on Telegram");
        }
        return joinChatDetailed(chatId.get());
    }

    /** Ссылка-приглашение — это токен доступа; в логах хэш не светим. */
    public static String maskInvite(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        int joinchat = url.indexOf("/joinchat/");
        if (joinchat >= 0) {
            return url.substring(0, joinchat + "/joinchat/".length()) + "***";
        }
        int plus = url.indexOf("/+");
        if (plus >= 0) {
            return url.substring(0, plus + 2) + "***";
        }
        return url;
    }

    /** Приводит «@name», «t.me/name», «https://t.me/+abc» к виду {@code https://t.me/...}. */
    public static String normalizeTelegramLink(String link) {
        if (link == null || link.isBlank()) {
            return "";
        }
        String value = link.strip();
        value = value.replaceFirst("(?i)^https?://", "");
        value = value.replaceFirst("(?i)^(?:www\\.)?t(?:elegram)?\\.me/", "");
        value = value.replaceFirst("^@", "");
        value = value.replaceFirst("^/", "");
        if (value.isBlank()) {
            return "";
        }
        return "https://t.me/" + value;
    }

    /** Проверяет, является ли чат каналом. */
    public boolean isChannel(long chatId) {
        try {
            TdApi.Chat chat = chatCached(chatId);
            return chat.type instanceof TdApi.ChatTypeSupergroup sg && sg.isChannel;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Сохраняет человека в контакты — так его потом можно найти по имени. */
    public void addContact(long userId, String firstName, String lastName) {
        TdApi.ImportedContact contact = new TdApi.ImportedContact();
        contact.firstName = firstName;
        contact.lastName = lastName == null ? "" : lastName;

        TdApi.AddContact request = new TdApi.AddContact();
        request.userId = userId;
        request.contact = contact;
        request.sharePhoneNumber = false;   // свой номер не раздаём
        perform(request);

        nameCache.remove(userId);
    }

    public List<TdApi.User> contacts(int limit) {
        List<TdApi.User> result = new ArrayList<>();
        long[] ids = ask(new TdApi.GetContacts()).userIds;
        // массив контактов тоже опционален: у аккаунта без них TDLib
        // отдаёт null, и список падал NPE вместо пустого ответа
        if (ids == null) {
            return result;
        }
        for (int i = 0; i < Math.min(ids.length, limit); i++) {
            try {
                result.add(ask(new TdApi.GetUser(ids[i])));
            } catch (it.tdlight.client.TelegramError e) {
                // удалённый/заблокированный контакт не должен прятать
                // остальной список; 429/420 и сетевые сбои идут наверх
                int code = e.getErrorCode();
                if (code < 400 || code >= 500 || code == 420 || code == 429) throw e;
                log.debug("Контакт {} недоступен: {}", ids[i], e.getMessage());
            }
        }
        return result;
    }

    private static void add(List<TdApi.Chat> found, TdApi.Chat chat) {
        if (chat != null && found.stream().noneMatch(known -> known.id == chat.id)) {
            found.add(chat);
        }
    }

    private static void attempt(String what, Runnable action) {
        try {
            action.run();
        } catch (it.tdlight.client.TelegramError e) {
            // 429/420 — лимит частоты, а не «ничего не найдено»; повтор/ошибка
            // должны дойти до инструмента, иначе пустой ответ врёт про мир.
            int code = e.getErrorCode();
            if (code < 400 || code >= 500 || code == 420 || code == 429) {
                throw e;
            }
            log.debug("Поиск «{}» не дал результата: {}", what, e.getMessage());
        }
    }

    /**
     * Поиск по тексту внутри чата, при желании только по одному отправителю.
     * Найденное вместе с тем, сколько его всего. Без общего числа не понять,
     * показали ли всё или верхушку, — а от этого зависит, уточнять ли запрос.
     
     */
    public record FoundMessages(List<TdApi.Message> messages, int total) {
        public boolean isEmpty() {
            return messages.isEmpty();
        }
    }

    public FoundMessages searchMessages(long chatId, String query, long senderId, int limit,
                                        long fromDaysAgo, long toDaysAgo) {
        int wanted = Math.max(1, limit);
        List<TdApi.Message> messages = new ArrayList<>();
        int total = 0;
        long fromMessageId = 0;
        // SearchChatMessages не умеет диапазон дат: без постраничного прохода
        // фильтр применялся только к одной самой новой странице, и поиск
        // «что было месяц назад» отвечал «ничего не найдено», хотя совпадения
        // были — просто глубже. Пять страниц — предохранитель от выкачивания
        // всей переписки.
        for (int page = 0; page < 5 && messages.size() < wanted; page++) {
            TdApi.SearchChatMessages request = new TdApi.SearchChatMessages();
            request.chatId = chatId;
            request.query = query;
            request.limit = 50;
            request.fromMessageId = fromMessageId;
            // TDLib требует offset <= 0 (0 — начать ровно с from_message_id,
            // отрицательное — захватить и более новые). offset=1 на второй
            // странице давал 400 «must be non-positive», и весь поиск глубже
            // первой страницы пропадал.
            request.offset = 0;
            if (senderId != 0) {
                request.senderId = new TdApi.MessageSenderUser(senderId);
            }
            TdApi.FoundChatMessages found = ask(request);
            if (found == null || found.messages == null || found.messages.length == 0) {
                break;
            }
            total = Math.max(total, found.totalCount);
            long oldestId = Long.MAX_VALUE;
            long oldestDate = Long.MAX_VALUE;
            boolean any = false;
            for (TdApi.Message message : found.messages) {
                // TDLib иногда кладёт null в массив результатов
                if (message == null) continue;
                // from_message_id сам входит в выдачу: на следующей странице
                // пропускаем его и всё, что уже видели (id больше курсора).
                if (fromMessageId != 0 && message.id >= fromMessageId) continue;
                any = true;
                if (message.id < oldestId) {
                    oldestId = message.id;
                    oldestDate = message.date;
                }
                if (withinDays(message.date, fromDaysAgo, toDaysAgo)) {
                    messages.add(message);
                    if (messages.size() >= wanted) break;
                }
            }
            if (!any || oldestId == fromMessageId) {
                break;
            }
            // результаты идут от новых к старым: если хвост страницы уже
            // старше нижней границы окна, глубже искать нечего
            if (fromDaysAgo > 0) {
                long cutoff = System.currentTimeMillis() / 1000 - fromDaysAgo * 86400L;
                if (oldestDate < cutoff) {
                    break;
                }
            }
            // Не break по «страница короче 50»: TDLib сам решает, сколько
            // вернуть, и 20 результатов при наличии сотен обрывали поиск.
            // Прогресс контролируется курсором: если он не сдвинулся — выходим.
            fromMessageId = oldestId;
        }
        return new FoundMessages(List.copyOf(messages), total);
    }

    private static boolean withinDays(int date, long fromDaysAgo, long toDaysAgo) {
        long now = System.currentTimeMillis() / 1000;
        if (fromDaysAgo > 0 && date < now - fromDaysAgo * 86400) {
            return false;
        }
        return !(toDaysAgo > 0 && date > now - toDaysAgo * 86400);
    }

    /**
     * Поиск по всем чатам сразу — когда неизвестно, где это было сказано.
     *
     * @param fromDaysAgo не старше стольких дней назад, 0 — без ограничения
     * @param toDaysAgo   не позже стольких дней назад, 0 — до сих пор
     */
    public FoundMessages searchAllMessages(String query, int limit, long fromDaysAgo, long toDaysAgo) {
        try {
            TdApi.SearchMessages request = new TdApi.SearchMessages();
            request.query = query;
            request.limit = limit;
            // «между неделей назад и вчера» — обычный человеческий способ вспоминать
            long now = System.currentTimeMillis() / 1000;
            request.minDate = fromDaysAgo > 0 ? (int) (now - fromDaysAgo * 86400) : 0;
            request.maxDate = toDaysAgo > 0 ? (int) (now - toDaysAgo * 86400) : 0;
            TdApi.FoundMessages found = ask(request);
            return found == null || found.messages == null
                    ? new FoundMessages(List.of(), 0)
                    // List.of(E...) падает NPE на null-элементе, а TDLib иногда
                    // отдаёт null в массиве — фильтруем так же, как searchMessages
                    : new FoundMessages(java.util.Arrays.stream(found.messages)
                            .filter(java.util.Objects::nonNull).toList(), found.totalCount);
        } catch (RuntimeException e) {
            // Пустой результат значит «ничего не найдено», а не «связь
            // упала»: пробрасываем, чтобы инструмент сказал правду.
            log.debug("Поиск по всем чатам не удался: {}", e.getMessage());
            throw e;
        }
    }

    /** Соседние сообщения — чтобы понять, о чём вообще шла речь. */
    public List<TdApi.Message> messagesAround(long chatId, long messageId, int before, int after) {
        TdApi.GetChatHistory request = new TdApi.GetChatHistory();
        request.chatId = chatId;
        request.fromMessageId = messageId;
        // отрицательное смещение захватывает и то, что было после искомого
        request.offset = -after;
        // limit обязан быть больше нуля: TDLib на 0 отвечает ошибкой, и окно
        // «ни до, ни после» (before=after=0) роняло инструмент вместо ответа
        request.limit = Math.max(1, after + 1 + before);
        TdApi.Messages messages = ask(request);
        // List.of(E...) падает NPE на null-элементе, а TDLib иногда отдаёт
        // null в массиве — фильтруем так же, как searchMessages
        List<TdApi.Message> result = messages == null || messages.messages == null
                ? new ArrayList<>() : java.util.Arrays.stream(messages.messages)
                        .filter(java.util.Objects::nonNull)
                        .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        result.sort((a, b) -> Long.compare(a.id, b.id));
        return result;
    }

    /**
     * Стикер так, как его понимает Telegram при отправке.
     * <p>
     * Здесь два разных идентификатора: локальный живёт только внутри текущей
     * сессии, а удалённый — постоянный, и именно им стикер отправляют. После
     * перезапуска локальный номер уже ничего не значит.
     *
     * @param remoteId постоянный идентификатор файла
     */
    public record StickerRef(long id, int fileId, String remoteId, String emoji, int width, int height, long setId) {}

    /** LRU: доступ обновляет позицию, вытесняется самый давно не.used —
     *  произвольный findFirst мог выкинуть ref, который модель возьмёт следующим шагом. */
    private final Map<Long, StickerRef> stickerFiles =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<>(16, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<Long, StickerRef> eldest) {
                            return size() > MAX_STICKER_REFS;
                        }
                    });
    /** Как у соседних кэшей: без предела структура росла месяцами аптайма. */
    private static final int MAX_STICKER_REFS = 2000;

    public void rememberSticker(TdApi.Sticker sticker) {
        if (sticker == null || sticker.sticker == null) {
            return;
        }
        String remote = sticker.sticker.remote == null ? "" : sticker.sticker.remote.id;
        stickerFiles.put(sticker.id, new StickerRef(sticker.id, sticker.sticker.id, remote,
                sticker.emoji == null ? "" : sticker.emoji, sticker.width, sticker.height, sticker.setId));
    }

    /**
     * Гифка так, как её понимает Telegram при отправке: локальный номер живёт
     * только внутри сессии, а удалённый — постоянный, им и отправляют.
     */
    public record AnimationRef(int fileId, String remoteId, int duration, int width, int height) {}

    private final Map<Long, AnimationRef> animations =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<>(16, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<Long, AnimationRef> eldest) {
                            return size() > MAX_ANIMATION_REFS;
                        }
                    });
    private static final int MAX_ANIMATION_REFS = 1000;

    /**
     * Запоминает гифку по локальному id файла. Как и со стикерами: без этого
     * её нельзя ни переслать, ни отправить потом.
     */
    public void rememberAnimation(TdApi.Animation animation) {
        if (animation == null || animation.animation == null) {
            return;
        }
        String remote = animation.animation.remote == null ? "" : animation.animation.remote.id;
        animations.put((long) animation.animation.id, new AnimationRef(
                animation.animation.id, remote,
                animation.duration, animation.width, animation.height));
    }

    /** Что известно про гифку по локальному id файла. */
    public Optional<AnimationRef> animation(long fileId) {
        AnimationRef exact = animations.get(fileId);
        if (exact != null) {
            return Optional.of(exact);
        }
        // модель нередко присылает длинные id в научной записи (5.36e+18),
        // и точность теряется ещё при разборе JSON. Тот же id, приведённый
        // к double, даёт ровно то же значение — по нему и находим.
        double target = (double) fileId;
        // synchronizedMap: итерация обязана держать монитор карты, иначе
        // параллельный put из описания вложения даёт ConcurrentModificationException
        synchronized (animations) {
            for (Map.Entry<Long, AnimationRef> entry : animations.entrySet()) {
                if ((double) entry.getKey() == target) {
                    log.debug("Гифка {} найдена по приблизительному id {}", fileId, entry.getKey());
                    return Optional.of(entry.getValue());
                }
            }
        }
        return Optional.empty();
    }

    /** Сохранённые в Telegram гифки (избранные анимации). */
    public List<TdApi.Animation> savedAnimations(int limit) {
        List<TdApi.Animation> result = new ArrayList<>();
        TdApi.Animations saved = ask(new TdApi.GetSavedAnimations());
        if (saved.animations == null) {
            return result;
        }
        for (TdApi.Animation animation : saved.animations) {
            if (animation == null) continue;
            rememberAnimation(animation);
            result.add(animation);
            if (result.size() >= limit) {
                break;
            }
        }
        return result;
    }

    /** Добавляет гифку в избранное — «забрать себе», как стикер. */
    public void saveAnimation(AnimationRef animation) {
        TdApi.AddSavedAnimation request = new TdApi.AddSavedAnimation(
                animation.remoteId().isEmpty()
                        ? new TdApi.InputFileId(animation.fileId())
                        : new TdApi.InputFileRemote(animation.remoteId()));
        perform(request);
    }

    /** @return что известно про стикер или пусто, если такой не попадался */
    public Optional<StickerRef> sticker(long stickerId) {
        StickerRef exact = stickerFiles.get(stickerId);
        if (exact != null) {
            return Optional.of(exact);
        }
        // Большие id модель иногда присылает в научной записи (5.36e+18),
        // теряя точность при разборе JSON. Тот же id, приведённый к double,
        // даёт то же значение — по нему и находим нужный стикер.
        double target = (double) stickerId;
        // synchronizedMap: доступ по access-order тоже меняет карту, поэтому
        // итерация без монитора ловит ConcurrentModificationException
        synchronized (stickerFiles) {
            for (Map.Entry<Long, StickerRef> entry : stickerFiles.entrySet()) {
                if ((double) entry.getKey() == target) {
                    log.debug("Стикер {} найден по приблизительному id {}", stickerId, entry.getKey());
                    return Optional.of(entry.getValue());
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Найти стикер, даже если в памяти его ещё нет: обходит установленные паки.
     * Нужно, когда id пришёл из прошлого запуска — карта в памяти пуста, а
     * стикер у неё действительно есть. Точное совпадение важнее приблизительного.
     */
    public Optional<StickerRef> findSticker(long stickerId) {
        Optional<StickerRef> known = sticker(stickerId);
        if (known.isPresent()) {
            return known;
        }
        double target = (double) stickerId;
        for (TdApi.StickerSetInfo info : stickerSets()) {
            try {
                TdApi.StickerSet set = ask(new TdApi.GetStickerSet(info.id));
                if (set == null || set.stickers == null) {
                    continue;
                }
                for (TdApi.Sticker candidate : set.stickers) {
                    // элементы массива опциональны: null ронял весь поиск
                    if (candidate != null
                            && (candidate.id == stickerId || (double) candidate.id == target)) {
                        rememberSticker(candidate);
                        log.debug("Стикер {} найден в паке {}", stickerId, info.name);
                        return Optional.ofNullable(stickerFiles.get(candidate.id));
                    }
                }
            } catch (RuntimeException e) {
                log.debug("Пак {} недоступен при поиске стикера: {}", info.name, e.getMessage());
            }
        }
        return Optional.empty();
    }

    /**
     * Пак целиком по короткому имени — тому, что стоит в ссылке
     * {@code t.me/addstickers/<имя>}. Стикеры пака запоминаются: без этого
     * их нельзя ни отправить, ни забрать себе поштучно.
     */
    public Optional<TdApi.StickerSet> stickerSet(String nameOrLink) {
        String name = stickerSetName(nameOrLink);
        if (name.isEmpty()) {
            return Optional.empty();
        }
        try {
            TdApi.SearchStickerSet request = new TdApi.SearchStickerSet();
            request.name = name;
            TdApi.StickerSet set = ask(request);
            if (set.stickers != null) {
                for (TdApi.Sticker sticker : set.stickers) {
                    rememberSticker(sticker);
                }
            }
            return Optional.of(set);
        } catch (RuntimeException e) {
            // 4xx — действительно «такого пака нет»; сетевой сбой и 5xx
            // должны дойти до инструмента, а не притворяться отсутствием
            if (e instanceof it.tdlight.client.TelegramError api
                    && api.getErrorCode() >= 400 && api.getErrorCode() < 500) {
                log.debug("Пак {} не нашёлся: {}", name, e.getMessage());
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * Поставить пак себе. Без этого он живёт только до перезапуска и не виден
     * в самом Telegram — а стикеры из неустановленного пака человек не пришлёт.
     */
    public void installStickerSet(long setId) {
        TdApi.ChangeStickerSet request = new TdApi.ChangeStickerSet();
        request.setId = setId;
        request.isInstalled = true;
        perform(request);
    }

    /** Свои паки: по ним видно, из чего вообще есть что выбрать. */
    public List<TdApi.StickerSetInfo> stickerSets() {
        try {
            TdApi.GetInstalledStickerSets request = new TdApi.GetInstalledStickerSets();
            request.stickerType = new TdApi.StickerTypeRegular();
            // List.of(...) на null-элементе бросает NPE, а TDLib иногда отдаёт
            // null внутри массива — фильтруем, как и в поиске сообщений
            return java.util.Arrays.stream(ask(request).sets)
                    .filter(java.util.Objects::nonNull).toList();
        } catch (RuntimeException e) {
            log.debug("Установленные паки недоступны: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Имя пака модель приносит как придётся: ссылкой, ссылкой без схемы,
     * с собачкой или просто именем. Telegram же понимает только короткое имя.
     */
    static String stickerSetName(String nameOrLink) {
        if (nameOrLink == null) {
            return "";
        }
        String name = nameOrLink.strip();
        int addstickers = name.lastIndexOf("addstickers/");
        if (addstickers >= 0) {
            name = name.substring(addstickers + "addstickers/".length());
        }
        // хвост ссылки вроде ?single и обрамление из скобок или кавычек
        int query = name.indexOf('?');
        if (query >= 0) {
            name = name.substring(0, query);
        }
        name = name.replace("@", "").strip();
        // модель часто приносит имя в кавычках или скобках; в настоящем
        // коротком имени таких символов не бывает, поэтому убираем только
        // обрамление с краёв, а не все вхождения внутри
        name = name.replaceAll("^[\\(\\[\\{<\"'«]+|[\\)\\]\\}>\"'»]+$", "");
        return name.replace("/", "").strip();
    }

    /** Сохранённые и недавние стикеры — то, чем она реально пользуется. */
    public List<TdApi.Sticker> savedStickers(int limit) {
        List<TdApi.Sticker> result = new ArrayList<>();
        try {
            java.util.Arrays.stream(ask(new TdApi.GetFavoriteStickers()).stickers)
                    .filter(java.util.Objects::nonNull).forEach(result::add);
        } catch (RuntimeException e) {
            log.debug("Избранные стикеры недоступны: {}", e.getMessage());
        }
        try {
            TdApi.GetRecentStickers recent = new TdApi.GetRecentStickers();
            TdApi.Sticker[] stickers = ask(recent).stickers;
            if (stickers != null) {
                for (TdApi.Sticker sticker : stickers) {
                    if (sticker != null && result.stream().noneMatch(known -> known.id == sticker.id)) {
                        result.add(sticker);
                    }
                }
            }
        } catch (RuntimeException e) {
            log.debug("Недавние стикеры недоступны: {}", e.getMessage());
        }
        result.forEach(this::rememberSticker);
        return result.size() > limit ? result.subList(0, limit) : result;
    }

    /**
     * Стикеры из всех установленных паков: не только те, что она уже кидала
     * (избранные/недавние), а вообще все, что у неё есть. Из каждого пака
     * берётся случайная выборка — иначе огромный пак затопит контекст.
     * <p>
     * Живой человек не листает весь список стикеров перед каждым сообщением,
     * но у него в голове есть общее представление о том, что у него вообще есть.
     * Так и здесь: модель знает, что у неё есть паки, и может открыть любой.
     */
    public List<TdApi.Sticker> allStickersForChoice(int perPack) {
        java.util.Set<Long> seen = new java.util.HashSet<>();
        List<TdApi.Sticker> result = new ArrayList<>();
        // сначала избранные — они самые важные
        try {
            TdApi.Sticker[] favorites = ask(new TdApi.GetFavoriteStickers()).stickers;
            if (favorites != null) {
                for (TdApi.Sticker sticker : favorites) {
                    if (sticker != null && seen.add(sticker.id)) {
                        result.add(sticker);
                    }
                }
            }
        } catch (RuntimeException e) {
            log.debug("Избранные стикеры недоступны: {}", e.getMessage());
        }
        // потом недавние
        try {
            TdApi.Sticker[] recent = ask(new TdApi.GetRecentStickers()).stickers;
            if (recent != null) {
                for (TdApi.Sticker sticker : recent) {
                    if (sticker != null && seen.add(sticker.id)) {
                        result.add(sticker);
                    }
                }
            }
        } catch (RuntimeException e) {
            log.debug("Недавние стикеры недоступны: {}", e.getMessage());
        }
        // потом по сэмплингу из каждого установленного пака
        for (TdApi.StickerSetInfo info : stickerSets()) {
            try {
                TdApi.StickerSet set = ask(new TdApi.GetStickerSet(info.id));
                if (set == null || set.stickers == null || set.stickers.length == 0) {
                    continue;
                }
                List<TdApi.Sticker> pool = new ArrayList<>(java.util.Arrays.stream(set.stickers)
                        .filter(java.util.Objects::nonNull).toList());
                if (pool.isEmpty()) {
                    continue;
                }
                java.util.Collections.shuffle(pool, java.util.concurrent.ThreadLocalRandom.current());
                int take = Math.min(perPack, pool.size());
                for (int i = 0; i < take; i++) {
                    TdApi.Sticker s = pool.get(i);
                    if (seen.add(s.id)) {
                        result.add(s);
                    }
                }
            } catch (RuntimeException e) {
                log.debug("Пак {} недоступен для сэмплинга: {}", info.name, e.getMessage());
            }
        }
        result.forEach(this::rememberSticker);
        return result;
    }

    /**
     * Установить пак по идентификатору стикера из чужого сообщения.
     * Возвращает имя пака или пустую строку, если не вышло.
     */
    public String installPackBySticker(long stickerId) {
        java.util.Optional<StickerRef> ref = sticker(stickerId);
        if (ref.isEmpty()) {
            return "";
        }
        TdApi.Sticker sticker;
        try {
            // обычно setId уже известен из кэша: пак мог быть ещё не установлен,
            // поэтому искать его среди установленных бесполезно
            if (ref.get().setId() != 0) {
                TdApi.StickerSet known = ask(new TdApi.GetStickerSet(ref.get().setId()));
                sticker = null;
                if (known != null && known.stickers != null) {
                    for (TdApi.Sticker s : known.stickers) {
                        if (s != null && s.id == stickerId) {
                            sticker = s;
                            break;
                        }
                    }
                }
            } else {
                sticker = null;
                for (TdApi.StickerSetInfo info : stickerSets()) {
                    try {
                        TdApi.StickerSet set = ask(new TdApi.GetStickerSet(info.id));
                        if (set == null || set.stickers == null) continue;
                        for (TdApi.Sticker s : set.stickers) {
                            if (s != null && s.id == stickerId) {
                                sticker = s;
                                break;
                            }
                        }
                        if (sticker != null) {
                            break;
                        }
                    } catch (RuntimeException ignore) { }
                }
            }
        } catch (RuntimeException e) {
            if (e instanceof it.tdlight.client.TelegramError api
                    && api.getErrorCode() >= 400 && api.getErrorCode() < 500) {
                log.debug("Не удалось найти пак стикера {}: {}", stickerId, e.getMessage());
                return "";
            }
            throw e;
        }
        if (sticker == null || sticker.setId == 0) {
            return "";
        }
        try {
            TdApi.StickerSet set = ask(new TdApi.GetStickerSet(sticker.setId));
            if (set == null) {
                return "";
            }
            if (!set.isInstalled) {
                installStickerSet(set.id);
            }
            log.info("Пак {} установлен из чужого стикера", set.name);
            return set.name;
        } catch (RuntimeException e) {
            if (e instanceof it.tdlight.client.TelegramError api
                    && api.getErrorCode() >= 400 && api.getErrorCode() < 500) {
                log.debug("Не удалось установить пак по стикеру: {}", e.getMessage());
                return "";
            }
            throw e;
        }
    }

    /**
     * Отправленное сообщение сначала получает временный номер, и только потом
     * Telegram присылает настоящий. Если отдать модели временный, она не сможет
     * ни поправить свою же реплику, ни удалить её: правка уйдёт в никуда.
     */


    public Optional<TdApi.Message> message(long chatId, long messageId) {
        return messageCache.optional(chatId + ":" + messageId, key -> {
            try {
                return Optional.ofNullable(ask(new TdApi.GetMessage(chatId, messageId)));
            } catch (it.tdlight.client.TelegramError e) {
                // Только «такого сообщения нет» — пусто. Таймаут/5xx/429
                // должны дойти до инструмента: иначе он скажет «не твоё» или
                // «не найдено» вместо «связь оборвалась».
                if (e.getErrorCode() >= 400 && e.getErrorCode() < 500
                        && e.getErrorCode() != 429 && e.getErrorCode() != 420) {
                    return Optional.empty();
                }
                throw e;
            }
        });
    }

    /** Uses this message's mention flag or the author of the message it replies to. */
    public boolean addressedToMe(TdApi.Message incoming) {
        if (incoming.isOutgoing) return false;
        if (incoming.containsUnreadMention) return true;
        if (!(incoming.replyTo instanceof TdApi.MessageReplyToMessage reply)) return false;
        if (reply.messageId <= 0 || (reply.chatId != 0 && reply.chatId != incoming.chatId)) return false;
        long replyChatId = incoming.chatId;
        try {
            TdApi.Message original = message(replyChatId, reply.messageId).orElse(null);
            return original != null && (original.isOutgoing
                    || (original.senderId instanceof TdApi.MessageSenderUser sender && sender.userId == myId()));
        } catch (RuntimeException e) {
            log.debug("Не удалось проверить автора сообщения {} в чате {}: {}",
                    reply.messageId, replyChatId, e.getMessage());
            return false;
        }
    }

    /** Найти обращение, которое могло уйти вверх за обычными репликами в группе. */
    public Optional<TdApi.Message> unreadGroupAddress(TdApi.Chat chat) {
        TdApi.Message head = chat.lastMessage;
        if (head != null && head.chatId == chat.id && head.id > chat.lastReadInboxMessageId && addressedToMe(head)) {
            return Optional.of(head);
        }
        if (chat.unreadMentionCount == 0) return Optional.empty();

        var request = new TdApi.SearchChatMessages();
        request.chatId = chat.id;
        request.query = "";
        request.limit = 10;
        request.filter = new TdApi.SearchMessagesFilterUnreadMention();
        TdApi.FoundChatMessages found = ask(request);
        if (found == null || found.messages == null) return Optional.empty();
        return java.util.Arrays.stream(found.messages)
                .filter(message -> message != null && message.chatId == chat.id
                        && message.id > chat.lastReadInboxMessageId
                        && !message.isOutgoing && message.containsUnreadMention)
                .max(java.util.Comparator.comparingLong(message -> message.id));
    }

    /** Текст правили или сообщение удалили — прежний ответ больше не верен. */
    public void forgetMessage(long chatId, long messageId) {
        messageCache.forget(chatId + ":" + messageId);
    }

    // ──────────────────────── Управление собственным профилем ────────────────────────

    /**
     * Меняет описание профиля («О себе»). Люди обновляют его, когда меняется
     * настроение, появляются новые интересы или просто хочется.
     */
    public boolean setBio(String bio) {
        try {
            perform(new TdApi.SetBio(bio == null ? "" : bio));
            log.info("Обновила описание профиля");
            return true;
        } catch (TelegramDelivery.Unavailable e) {
            log.info("Не удалось обновить описание: Telegram недоступен");
            return false;
        } catch (RuntimeException e) {
            log.debug("Не удалось обновить описание: {}", e.getMessage());
            return false;
        }
    }

    /** Текущее описание профиля; пусто — не удалось прочитать (не «био пустое»). */
    public Optional<String> myBioIfKnown() {
        try {
            TdApi.UserFullInfo info = ask(new TdApi.GetUserFullInfo(myId));
            return Optional.of(info.bio == null || info.bio.text == null ? "" : info.bio.text);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public String myBio() {
        return myBioIfKnown().orElse("");
    }

    /**
     * Меняет имя (first_name / last_name). Люди меняют никнеймы, добавляют
     * эмодзи, убирают фамилию — это нормально.
     */
    public boolean setName(String firstName, String lastName) {
        try {
            perform(new TdApi.SetName(
                    firstName == null ? "" : firstName,
                    lastName == null ? "" : lastName));
            log.info("Обновила имя: {} {}", firstName, lastName);
            return true;
        } catch (TelegramDelivery.Unavailable e) {
            log.info("Не удалось обновить имя: Telegram недоступен");
            return false;
        } catch (RuntimeException e) {
            log.debug("Не удалось обновить имя: {}", e.getMessage());
            return false;
        }
    }

    /** Текущее имя; пусто — не удалось прочитать (не «имени нет»). */
    public Optional<String> myNameIfKnown() {
        try {
            TdApi.User me = ask(new TdApi.GetMe());
            String first = me.firstName == null ? "" : me.firstName;
            String last = me.lastName == null ? "" : me.lastName;
            return Optional.of(last.isEmpty() ? first : first + " " + last);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public String myName() {
        return myNameIfKnown().orElse("");
    }

    /**
     * Ставит фото профиля из локального файла. Загружает через TDLib
     * (InputFileLocal), а не через HTTP — так надёжнее и без лишних зависимостей.
     */
    public boolean setProfilePhoto(Path photoPath) {
        if (!Files.exists(photoPath)) {
            log.debug("Файл аватарки не найден: {}", photoPath);
            return false;
        }
        try {
            TdApi.InputFileLocal file = new TdApi.InputFileLocal(photoPath.toAbsolutePath().toString());
            TdApi.InputChatPhotoStatic photo = new TdApi.InputChatPhotoStatic(file);
            perform(new TdApi.SetProfilePhoto(photo, false));
            log.info("Обновила аватарку: {}", photoPath.getFileName());
            return true;
        } catch (TelegramDelivery.Unavailable e) {
            log.info("Не удалось обновить аватарку: Telegram недоступен");
            return false;
        } catch (RuntimeException e) {
            log.debug("Не удалось обновить аватарку: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Ставит музыку профиля из локального аудиофайла.
     * Загружает через TDLib (InputFileLocal), а не через HTTP.
     */
    public boolean setProfileMusic(Path audioPath, String title, String performer, int duration) {
        if (!Files.exists(audioPath)) {
            log.debug("Аудиофайл не найден: {}", audioPath);
            return false;
        }
        try {
            TdApi.InputAudio audio = new TdApi.InputAudio();
            audio.audio = new TdApi.InputFileLocal(audioPath.toAbsolutePath().toString());
            audio.duration = duration;
            audio.title = title;
            audio.performer = performer;
            TdApi.AddProfileAudio request = new TdApi.AddProfileAudio();
            request.audio = audio;
            perform(request);
            log.info("Обновила музыку профиля: {}", audioPath.getFileName());
            return true;
        } catch (TelegramDelivery.Unavailable e) {
            log.info("Не удалось обновить музыку профиля: Telegram недоступен");
            return false;
        } catch (RuntimeException e) {
            log.debug("Не удалось обновить музыку профиля: {}", e.getMessage());
            return false;
        }
    }

    /** Удаляет музыку профиля по file_id. */
    public boolean removeProfileMusic(int fileId) {
        try {
            perform(new TdApi.RemoveProfileAudio(fileId));
            log.info("Удалила музыку профиля: {}", fileId);
            return true;
        } catch (TelegramDelivery.Unavailable e) {
            return false;
        } catch (RuntimeException e) {
            log.debug("Не удалось удалить музыку профиля: {}", e.getMessage());
            return false;
        }
    }

    /** Список музыки профиля (file_id, title, performer); пусто — прочитать не удалось. */
    public java.util.Optional<List<ProfileAudio>> profileMusicIfKnown() {
        try {
            TdApi.Audios audios = ask(new TdApi.GetUserProfileAudios(myId(), 0, 20));
            List<ProfileAudio> result = new ArrayList<>();
            if (audios != null && audios.audios != null) {
                for (TdApi.Audio audio : audios.audios) {
                    // элементы массива опциональны, а внутри ещё и файл:
                    // без проверок список музыки падал NPE на первом таком
                    if (audio == null || audio.audio == null) {
                        continue;
                    }
                    // у аудио без тегов title/performer приходят null: моя_музыка
                    // и clear_my_music звали isEmpty() и падали на таком треке
                    result.add(new ProfileAudio(audio.audio.id,
                            audio.title == null ? "" : audio.title,
                            audio.performer == null ? "" : audio.performer,
                            audio.duration));
                }
            }
            return java.util.Optional.of(List.copyOf(result));
        } catch (RuntimeException e) {
            log.debug("Не удалось получить музыку профиля: {}", e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /** Список музыки профиля; пусто — нет или не прочитано. */
    public List<ProfileAudio> getProfileMusic() {
        return profileMusicIfKnown().orElse(List.of());
    }

    public record ProfileAudio(long fileId, String title, String performer, int duration) {}

    /** Удаляет все фото профиля. false — удалить не удалось (в т.ч. список не прочитан). */
    public boolean deleteAllProfilePhotos() {
        try {
            // «Не прочиталось» и «фотографий нет» — разные вещи: пустой
            // список после сбоя GetMe раньше давал ложное «удалено».
            java.util.Optional<List<Long>> known = myProfilePhotoIdsIfKnown();
            if (known.isEmpty()) {
                return false;
            }
            for (long id : known.get()) {
                perform(new TdApi.DeleteProfilePhoto(id));
            }
            log.info("Удалила фото профиля");
            return true;
        } catch (TelegramDelivery.Unavailable e) {
            return false;
        } catch (RuntimeException e) {
            log.debug("Не удалось удалить фото профиля: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Список собственных фото профиля (file_id); пусто — список прочитать
     * не удалось. Старый {@link #myProfilePhotoIds()} оставлен для вызовов,
     * которым «не знаю» и «нет фото» безразличны.
     */
    public java.util.Optional<List<Long>> myProfilePhotoIdsIfKnown() {
        try {
            java.util.LinkedHashSet<Long> ids = new java.util.LinkedHashSet<>();
            TdApi.User me = ask(new TdApi.GetMe());
            if (me == null) {
                return java.util.Optional.empty();
            }
            if (me.profilePhoto != null) {
                ids.add(me.profilePhoto.id);
            }
            TdApi.UserFullInfo full = ask(new TdApi.GetUserFullInfo(myId()));
            if (full == null) {
                return java.util.Optional.empty();
            }
            if (full.personalPhoto != null) ids.add(full.personalPhoto.id);
            if (full.photo != null) ids.add(full.photo.id);
            if (full.publicPhoto != null) ids.add(full.publicPhoto.id);
            return java.util.Optional.of(List.copyOf(ids));
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
    }

    /** Список собственных фото профиля (file_id); пусто — нет или не прочитано. */
    public List<Long> myProfilePhotoIds() {
        return myProfilePhotoIdsIfKnown().orElse(List.of());
    }
}
