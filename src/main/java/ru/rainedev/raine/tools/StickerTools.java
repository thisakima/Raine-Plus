package ru.rainedev.raine.tools;

import it.tdlight.jni.TdApi;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.phone.ControlMarkers;
import ru.rainedev.raine.telegram.Telegram;
import ru.rainedev.raine.telegram.TelegramActions;
import ru.rainedev.raine.vision.TelegramMedia;

/**
 * Стикеры. Вынесены отдельно, потому что их три и они самостоятельны:
 * посмотреть свои, забрать понравившийся чужой, отправить.
 */
public final class StickerTools {

    private static final Logger log = LoggerFactory.getLogger(StickerTools.class);

    /** Столько стикеров помещается в избранном и недавних. */
    private static final int LIMIT = 40;

    private final Telegram telegram;
    private final TelegramActions actions;
    private TelegramMedia media;

    /**
     * Короткие номера стикеров: 64-битный id модель переписывает с ошибкой,
     * а «12» — нет. Номер показывается в списке и принимается при отправке.
     */
    private final ru.rainedev.raine.core.RefIndex refs = ru.rainedev.raine.core.ShortRefs.STICKERS;

    /** Отправлять стикер можно ровно туда же, куда и обычное сообщение. */
    private java.util.function.LongPredicate allowed = chatId -> true;

    public StickerTools(Telegram telegram, TelegramActions actions) {
        this.telegram = telegram;
        this.actions = actions;
    }

    public void allowedTo(java.util.function.LongPredicate allowed) {
        this.allowed = allowed;
    }

    public void media(TelegramMedia media) {
        this.media = media;
    }

    /**
     * Сколько стикеров брать из каждого пака при широком списке. Три —
     * разумный компромисс: выбор достаточный, а описание быстрое.
     */
    private static final int PER_PACK = 3;

    /** Больше описаний в памяти не держим: стикеров, увиденных за месяцы,
     *  бывают тысячи, и кэш без предела растёт вместе с аптаймом. */
    private static final int MAX_DESCRIPTIONS = 500;

    /**
     * Описания стикеров кэшируются в памяти: каждый раз прогонять их через
     * модель зрения — это секунды ожидания на каждое сообщение. Vision
     * кэширует на диск, но даже чтение диска и разбор строк ощутимы,
     * когда стикеров десятки.
     */
    private final java.util.Map<Long, String> descriptionCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Список своих стикеров с описанием каждого.
     * <p>
     * Одного эмодзи мало: по нему не выбрать, какой стикер уместен сейчас.
     * Описания берутся зрением и кэшируются, поэтому список стоит дорого
     * только в первый раз.
     */
    public Tool list() {
        return Tool.simple("sticker_list", "Returns your stickers with a description of each — "
                + "a sample from every installed pack plus your favourites and recent ones. "
                + "Use this before #sticker_send to pick one that fits the mood.", arguments -> {
                    // живые люди не выбирают стикер из «последних использованных» —
                    // они в голове держат все свои паки. Так и здесь: сэмпл из каждого
                    List<TdApi.Sticker> stickers = telegram.allStickersForChoice(PER_PACK);
                    if (stickers.isEmpty()) {
                        String packs = packsOfMine();
                        return packs.isEmpty()
                                ? "You have no saved stickers yet."
                                : "You have no stickers yet, but you have packs." + packs;
                    }
                    return describe(stickers) + packsOfMine();
                });
    }

    /**
     * Целый пак по ссылке. Присланный пак — обычный подарок в переписке,
     * и брать из него можно было бы только то, что человек прислал поштучно:
     * поиск по имени открывает весь набор разом.
     */
    public Tool pack() {
        return Tool.named("sticker_pack")
                .describedAs("Opens a whole sticker pack and keeps it: pass a t.me/addstickers/... link "
                        + "or just the pack name. Returns every sticker in it, ready for #sticker_send.")
                .requiredString("name", "Pack link or its short name")
                .build(arguments -> {
                    String name = arguments.path("name").asText("");
                    var found = telegram.stickerSet(name);
                    if (found.isEmpty()) {
                        return "There is no such sticker pack. Check the link or the name.";
                    }
                    TdApi.StickerSet set = found.get();
                    if (!set.isInstalled) {
                        // ставим себе: иначе пак живёт до перезапуска и в Telegram его не видно
                        telegram.installStickerSet(set.id);
                    }
                    // Сам массив тоже бывает null: Telegram.stickerSet это
                    // уже учитывает, и без проверки здесь был бы NPE
                    int total = set.stickers == null ? 0 : set.stickers.length;
                    log.info("Пак {} ({}) открыт, стикеров: {}", set.name, set.title, total);
                    // stream(...).toList, а не List.of: TDLib иногда кладёт
                    // null в массив, а List.of на нём бросает NPE
                    List<TdApi.Sticker> all = set.stickers == null ? List.of()
                            : java.util.Arrays.stream(set.stickers)
                                    .filter(java.util.Objects::nonNull).toList();
                    List<TdApi.Sticker> shown = all.size() > LIMIT ? all.subList(0, LIMIT) : all;
                    // total — число РЕАЛЬНЫХ стикеров, а не длина массива с
                    // null-дырами: иначе «Первые 40 из 45» при 43 настоящих
                    String tail = all.size() > LIMIT
                            ? "\nFirst %d of %d stickers.".formatted(LIMIT, all.size())
                            : "";
                    return "Pack \"%s\" is yours now.\n%s%s".formatted(set.title, describe(shown), tail);
                });
    }

    /**
     * Список с описаниями. Описания берутся из кэша в памяти, а если стикер
     * ещё не описан — описываются параллельно, чтобы первый вызов не тормозил
     * весь чат на полминуты.
     */
    private String describe(List<TdApi.Sticker> stickers) {
        // Чистим кэш ДО описания пачки, а не из параллельных задач: clear()
        // внутри задачи стирал описания, уже полученные для этой же пачки, и
        // список показывал их пустыми. Потеря старых описаний безвредна —
        // недостающие досчитаются при следующем показе.
        if (descriptionCache.size() > MAX_DESCRIPTIONS) {
            descriptionCache.clear();
        }
        // те, что уже описаны, отдаются мгновенно; остальные — параллельно
        List<TdApi.Sticker> toDescribe = new java.util.ArrayList<>();
        for (TdApi.Sticker sticker : stickers) {
            if (!descriptionCache.containsKey(sticker.id)) {
                toDescribe.add(sticker);
            }
        }
        if (!toDescribe.isEmpty() && media != null) {
            // shutdownNow в finally: close() у пула ждёт завершения всех задач,
            // и стикер, чьё описание зависло, держал бы весь список
            var pool = java.util.concurrent.Executors.newFixedThreadPool(
                    Math.min(6, toDescribe.size()),
                    Thread.ofVirtual().name("raine-sticker-", 0).factory());
            try {
                List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
                for (TdApi.Sticker sticker : toDescribe) {
                    futures.add(pool.submit(() -> {
                        String desc = media.describeSticker(sticker);
                        // пустое описание в кэш не кладём: это отказ модели или
                        // сетевой сбой, а не «стикер без содержания» — иначе
                        // отказ стал бы вечным описанием и стикер выбирали
                        // бы вслепую по эмодзи до рестарта процесса
                        if (desc != null && !desc.isBlank()) {
                            descriptionCache.put(sticker.id, desc);
                        }
                    }));
                }
                // Общий дедлайн на всю пачку, а не по 2 минуты на каждый
                // стикер: сорок зависших описаний иначе держали бы ход
                // восемьдесят минут.
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(2);
                for (java.util.concurrent.Future<?> f : futures) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        for (java.util.concurrent.Future<?> rest : futures) {
                            rest.cancel(true);
                        }
                        log.debug("Описания стикеров не уложились в 2 мин — пропускаю оставшиеся");
                        break;
                    }
                    try {
                        // зрение ходит в сеть: без таймаута зависший запрос
                        // подвесил бы весь список стикеров, а с ним и ход
                        f.get(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (java.util.concurrent.TimeoutException e) {
                        f.cancel(true);
                        log.debug("Описание стикера не уложилось в общий дедлайн — пропускаю");
                        break;
                    } catch (java.util.concurrent.ExecutionException e) {
                        // один стикер не описался — не повод ронять весь список
                        log.debug("Стикер не описался: {}", e.getMessage());
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        StringBuilder out = new StringBuilder("<stickers>\n");
        for (TdApi.Sticker sticker : stickers) {
            out.append("<sticker ref=\"").append(refs.refFor(sticker.id))
                    .append("\" sticker_id=\"").append(sticker.id)
                    .append("\" emoji=\"").append(ControlMarkers.attr(sticker.emoji == null ? "" : sticker.emoji))
                    .append("\">");
            String desc = descriptionCache.getOrDefault(sticker.id, "");
            if (!desc.isBlank()) {
                // описание приходит от модели зрения: это чужой текст,
                // и без чистки угловые скобки ломали бы разметку списка
                out.append('\n').append(ControlMarkers.sanitize(desc.strip())).append('\n');
            }
            out.append("</sticker>\n");
        }
        return out.append("</stickers>").toString();
    }

    /**
     * Имена своих паков идут следом за стикерами — без них она не знает,
     * что у неё вообще есть, и открывать ей нечего. Описания здесь не нужны:
     * содержимое покажет #sticker_pack, а список должен оставаться дешёвым.
     */
    private String packsOfMine() {
        List<TdApi.StickerSetInfo> sets = telegram.stickerSets();
        if (sets.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("\n<sticker_packs>\n");
        for (TdApi.StickerSetInfo set : sets) {
            // имя и название — чужой текст: без attr кавычка в названии
            // пака ломала бы разметку и подделывала бы элементы списка
            out.append("<pack name=\"").append(ControlMarkers.attr(set.name))
                    .append("\" title=\"").append(ControlMarkers.attr(set.title))
                    .append("\" stickers=\"").append(set.size).append("\" />\n");
        }
        return out.append("</sticker_packs>\nOpen any of them with #sticker_pack.").toString();
    }

    /**
     * Установить себе весь пак, из которого пришёл чужой стикер. Когда
     * собеседник кидает классный стикер, живой человек часто забирает себе
     * весь набор, а не одну штуку.
     */
    public Tool savePack() {
        return Tool.named("sticker_save_pack")
                .describedAs("Installs the whole sticker pack that a received sticker belongs to. "
                        + "Use this when someone sent a sticker you really liked and you want "
                        + "the whole pack, not just one sticker.")
                .optionalInteger("ref", "Short sticker number from sticker_list (preferred)")
                .optionalString("sticker_id", "The sticker_id from sticker_list, if you have it")
                .build(arguments -> {
                    java.util.Optional<Telegram.StickerRef> sticker = resolve(arguments);
                    if (sticker.isEmpty()) {
                        return "I don't know that sticker. Use sticker_list to see yours.";
                    }
                    String packName = telegram.installPackBySticker(sticker.get().id());
                    if (packName.isEmpty()) {
                        // installPackBySticker возвращает имя и для уже
                        // установленного пака — сюда попадает только «не смогла»
                        return "Couldn't find the pack for that sticker.";
                    }
                    log.info("Пак {} установлен по чужому стикеру", packName);
                    return "Pack \"%s\" installed. Use #sticker_pack with this name to see all stickers in it, "
                            .formatted(packName)
                            + "or pick one right away with #sticker_list.";
                });
    }

    /**
     * Стикер по короткому номеру или по настоящему id. Номер надёжнее:
     * длинный id модель иногда переписывает с ошибкой.
     */
    private java.util.Optional<Telegram.StickerRef> resolve(com.fasterxml.jackson.databind.JsonNode arguments) {
        long ref = ru.rainedev.raine.core.Numbers.longAt(arguments, "ref", 0);
        if (ref > 0 && ref <= Integer.MAX_VALUE) {
            java.util.OptionalLong id = refs.idFor((int) ref);
            if (id.isPresent()) {
                return telegram.findSticker(id.getAsLong());
            }
        }
        long stickerId = ru.rainedev.raine.core.Numbers.longAt(arguments, "sticker_id", 0);
        if (stickerId != 0) {
            return telegram.findSticker(stickerId);
        }
        return java.util.Optional.empty();
    }

    /** Понравившийся чужой стикер можно забрать себе. */
    public Tool save() {
        return Tool.named("sticker_save")
                .describedAs("Saves a sticker so you can use it later. Use this if you liked a sticker someone sent.")
                .optionalInteger("ref", "Short sticker number from sticker_list (preferred)")
                .optionalString("sticker_id", "The sticker_id from sticker_list, if you have it")
                .build(arguments -> {
                    java.util.Optional<Telegram.StickerRef> sticker = resolve(arguments);
                    if (sticker.isEmpty()) {
                        return "You have not seen that sticker. Use sticker_list, open a pack with "
                                + "sticker_pack, or save one you were sent.";
                    }
                    actions.saveSticker(sticker.get());
                    log.info("Стикер сохранён: ref={}", arguments.path("ref").asText(""));
                    return "Sticker saved.";
                });
    }

    /** Стикер вместо слов — иногда точнее любого текста. */
    public Tool send(long chatId) {
        return Tool.named("sticker_send")
                .describedAs("Sends one of your saved stickers. Call sticker_list first to see what you have.")
                .optionalInteger("ref", "Short sticker number from sticker_list (preferred)")
                .optionalString("sticker_id", "The sticker_id from sticker_list, if you have it")
                .optionalString("reply_to_message_id",
                        "Optional. Quote a specific message — a sticker in reply to something said earlier.")
                .optionalInteger("topic_id", "Forum topic ID; inferred from the reply when omitted")
                .build(arguments -> {
                    // Pred-затвор остался от прошлой архитектуры ограничений:
                    // код больше не решает, кому ей писать. Сейчас всегда true.
                    // отправить можно всё, что ей известно: избранное, недавнее,
                    // открытый пак, присланный только что стикер
                    java.util.Optional<Telegram.StickerRef> sticker = resolve(arguments);
                    if (sticker.isEmpty()) {
                        log.info("Стикер не найден (ref={}, id={}) — не отправляю",
                                arguments.path("ref").asText(""), arguments.path("sticker_id").asText(""));
                        return "You don't have this sticker. Call sticker_list to see yours, "
                                + "or sticker_pack to open a pack.";
                    }
                    MessageTarget target = MessageTarget.resolve(arguments, chatId, id -> telegram.message(chatId, id));
                    long messageId = actions.sendStickerInTopic(chatId, sticker.get(), target.replyId(), target.topic());
                    log.info("Стикер отправлен в чат {} (ref={})", chatId, arguments.path("ref").asText(""));
                    // куда — в результате: след действия для её памяти дня
                    String title;
                    try {
                        title = telegram.chat(chatId).title;
                    } catch (RuntimeException e) {
                        title = "chat";
                    }
                    return "Sticker sent to " + title + " (chat_id=" + chatId
                            + ", message_id=" + messageId + ").";
                });
    }
}
