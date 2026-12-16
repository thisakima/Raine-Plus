package ru.rainedev.raine.vision;

import it.tdlight.jni.TdApi;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.phone.ChatKind;
import ru.rainedev.raine.phone.MediaDescriber;
import ru.rainedev.raine.telegram.Telegram;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Скачивает вложение из Telegram и передаёт его зрению. */
public final class TelegramMedia implements MediaDescriber {

    private static final Logger log = LoggerFactory.getLogger(TelegramMedia.class);

    private final Telegram telegram;
    private final Vision vision;
    private final Supplier<List<Message>> context;

    /** Слух: полное описание звука, а не только слова. Подключается снаружи. */
    private ru.rainedev.raine.speech.SpeechToText hearing;

    /** Ролики в каналах покадрово не разбираются — внутренняя экономия,
     *  конфигом больше не задаётся (прежний дефолт false). */
    private boolean videoInChannels = false;

    public TelegramMedia(Telegram telegram, Vision vision, Supplier<List<Message>> context) {
        this.telegram = telegram;
        this.vision = vision;
        this.context = context;
    }

    public void videoInChannels(boolean allowed) {
        this.videoInChannels = allowed;
    }

    public void hearing(ru.rainedev.raine.speech.SpeechToText hearing) {
        this.hearing = hearing;
    }

    @Override
    public boolean nativeVision() {
        return vision.nativeVision();
    }

    @Override
    public boolean needsTextWarmup(TdApi.Message message) {
        if (message == null || message.content == null || !vision.nativeVision()) {
            return true;
        }
        // Эти типы при нативном зрении идут байтами и текстом не дублируются.
        return !(message.content instanceof TdApi.MessagePhoto
                || message.content instanceof TdApi.MessageSticker
                || message.content instanceof TdApi.MessageGift);
    }

    @Override
    public boolean videoNeedsText(TdApi.Message message) {
        if (message == null || message.content == null) return false;
        return switch (message.content) {
            case TdApi.MessageVideo video -> video.video != null;
            case TdApi.MessageAnimation animation -> animation.animation != null;
            case TdApi.MessageDocument document -> document.document != null
                    && kindOf(document) == Vision.Kind.VIDEO;
            default -> false;
        };
    }

    @Override
    public String describe(TdApi.Message message) {
        if (message == null || message.content == null) {
            return "";
        }
        return switch (message.content) {
            case TdApi.MessagePhoto photo -> look(largest(photo.photo), Vision.Kind.PHOTO);
            case TdApi.MessageSticker sticker -> {
                // запоминаем: без этого её нельзя ни сохранить, ни отправить
                telegram.rememberSticker(sticker.sticker);
                yield sticker.sticker == null ? "" : look(fileOf(sticker.sticker.sticker), Vision.Kind.STICKER);
            }
            // у подарка есть вид и цена — без них «подарок» ничего не говорит
            case TdApi.MessageGift gift -> gift(gift);
            case TdApi.MessageVoiceNote voice -> voice.voiceNote == null
                    ? heard(message, "voice")
                    : audio(message, fileOf(voice.voiceNote.voice), "voice");
            case TdApi.MessageVideoNote videoNote -> {
                // в кружке есть и картинка, и речь; describeVideo добавляет
                // расшифровку звука, только если внешний слух настроен и сработал.
                // Если видео не разобралось или звука в описании нет — хотя бы
                // расшифровка самого Telegram, иначе речь пропадает
                String seen = videoNote.videoNote == null ? "" : watch(fileOf(videoNote.videoNote.video));
                if (seen.isBlank()) {
                    yield videoNote.videoNote == null ? heard(message, "video_note")
                            : audio(message, fileOf(videoNote.videoNote.video), "video_note");
                }
                if (seen.contains("<f track=\"audio\">")) {
                    yield seen;
                }
                String transcript = heard(message, "video_note");
                yield transcript.isBlank() ? seen : seen + "\n" + transcript;
            }
            case TdApi.MessageVideo video -> video.video == null ? ""
                    : (vision.nativeVision()
                            // кадры уже уходят байтами: повторно декодировать их
                            // ради описания незачем, нужен только звук
                            ? nativeVideoText(message, fileOf(video.video.video))
                            : watchOrGlance(message, fileOf(video.video.video), thumbnailOf(video.video.thumbnail)));
            case TdApi.MessageAnimation animation -> {
                if (animation.animation != null) {
                    telegram.rememberAnimation(animation.animation);
                }
                yield animation.animation == null ? ""
                        : (vision.nativeVision()
                                ? nativeVideoText(message, fileOf(animation.animation.animation))
                                : watchOrGlance(message, fileOf(animation.animation.animation),
                                        thumbnailOf(animation.animation.thumbnail)));
            }
            // роликом, присланным файлом, каналы пользуются чаще всего: по типу
            // сообщения это документ, и без разбора имени он уходил бы в разбор
            // картинки, где из видео не видно ничего
            case TdApi.MessageDocument document -> document.document == null ? "" : switch (kindOf(document)) {
                case VIDEO -> vision.nativeVision()
                        ? nativeVideoText(message, fileOf(document.document.document))
                        : watchOrGlance(message, fileOf(document.document.document),
                                thumbnailOf(document.document.thumbnail));
                case PHOTO -> look(fileOf(document.document.document), Vision.Kind.PHOTO);
                default -> "";
            };
            default -> "";
        };
    }

    /**
     * Текст к видео, кадры которого уже приложены нативно: только звук.
     * В каналах с выключенным покадровым разбором остаётся заставка без
     * звуковой дорожки — полная загрузка ролика там дороже смысла.
     */
    private String nativeVideoText(TdApi.Message message, Optional<Integer> fileId) {
        if (inChannel(message) && !videoInChannels) {
            return "";
        }
        // звук — это повторное скачивание всего ролика: гигабайтный файл
        // не должен синхронно тянуться только ради дорожки
        if (fileId.isPresent() && telegram.fileSize(fileId.get()) > MAX_VIDEO_BYTES) {
            return "";
        }
        return audio(message, fileId, "video");
    }

    /**
     * Ролик смотрится либо целиком, либо одним взглядом на заставку.
     * <p>
     * В ленте канала посты пролистывают, и покадровый разбор с расшифровкой
     * звука обходится там дороже, чем весь остальной день переписки: каждый
     * кадр — отдельное обращение к зрению, и идут они друг за другом. Понять
     * пост хватает и заставки. В личной переписке наоборот: ролик там часть
     * разговора, и его смотрят целиком.
     */
    private String watchOrGlance(TdApi.Message message, Optional<Integer> video, Optional<Integer> thumbnail) {
        return watchOrGlance(inChannel(message) && !videoInChannels,
                () -> watch(video),
                () -> thumbnail.map(file -> look(Optional.of(file), Vision.Kind.VIDEO)).orElse(""));
    }

    /**
     * @param onlyGlance смотреть лишь на заставку, не трогая сам ролик
     */
    static String watchOrGlance(boolean onlyGlance, java.util.function.Supplier<String> watch,
                                java.util.function.Supplier<String> glance) {
        if (onlyGlance) {
            String glanced = glance.get();
            // заставки могло не быть (ролик без миниатюры): пустота в разметке
            // выглядит так, будто вложения не было вовсе
            return glanced.isBlank()
                    ? "<video description>\nThis media type is not supported\n</video>\n"
                    : glanced;
        }
        String seen = watch.get();
        if (!seen.isBlank()) {
            return seen;
        }
        // формат не поддался разбору — хотя бы заставка
        String glanced = glance.get();
        return glanced.isBlank()
                // пустота в разметке выглядит так, будто вложения не было вовсе
                ? "<video description>\nThis media type is not supported\n</video>\n"
                : glanced;
    }

    private boolean inChannel(TdApi.Message message) {
        try {
            return ChatKind.of(telegram.chatCached(message.chatId)) == ChatKind.CHANNEL;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Optional<Integer> thumbnailOf(TdApi.Thumbnail thumbnail) {
        return thumbnail == null ? Optional.empty() : fileOf(thumbnail.file);
    }

    /** Расширения, по которым видно, что внутри файла. */
    private static final List<String> VIDEO_EXTENSIONS =
            // .gif здесь нет, хотя формально это анимация: FrameGrab не умеет
            // демуксить GIF, и каждый gif-документ уходил бы в заглушку
            // «формат не поддержан». GIF разбирается как фото (первый кадр)
            List.of(".mp4", ".mov", ".mkv", ".webm", ".avi", ".m4v", ".3gp");
    private static final List<String> IMAGE_EXTENSIONS =
            List.of(".jpg", ".jpeg", ".png", ".webp", ".bmp", ".gif");

    static Vision.Kind kindOf(TdApi.MessageDocument document) {
        String name = document.document.fileName == null ? "" : document.document.fileName.toLowerCase(java.util.Locale.ROOT);
        if (VIDEO_EXTENSIONS.stream().anyMatch(name::endsWith)) {
            return Vision.Kind.VIDEO;
        }
        if (IMAGE_EXTENSIONS.stream().anyMatch(name::endsWith)) {
            return Vision.Kind.PHOTO;
        }
        return Vision.Kind.STICKER;   // ни то ни другое — смотреть нечего
    }

    /**
     * Голосовое без расшифровки — потерянное сообщение: видно, что оно было,
     * а что сказали, неизвестно.
     */
    private String heard(TdApi.Message message, String tag) {
        return telegram.recognizeSpeech(message.chatId, message.id)
                // подписью, а не тегом: расшифровка лежит внутри разметки самого
                // сообщения, и лишний тег там путается с её собственными
                .map(text -> "[%s transcription]: %s\n".formatted(tag, text.strip()))
                .orElse("");
    }

    /**
     * Звук из сообщения — целиком, а не только слова.
     * <p>
     * Голосовое или кружок — это не всегда речь: там бывает музыка, смех,
     * шум улицы, тон, которым сказано. Распознавание Telegram отдаёт голый
     * текст и молчит, если речи нет вовсе (человек прислал песню). Свой слух
     * описывает всё: слова, эмоцию, интонацию, музыку, фон.
     * <p>
     * Свой слух идёт первым, когда он настроен; если он не справился —
     * остаётся расшифровка Telegram. Когда нет и её — честно говорим, что
     * звук был, но разобрать его не вышло: молчание читается как «ничего не
     * прислали».
     */
    private String audio(TdApi.Message message, Optional<Integer> fileId, String tag) {
        String described = "";
        if (hearing != null && hearing.isAvailable()) {
            described = fileId.flatMap(telegram::download)
                    .map(file -> {
                        java.nio.file.Path extracted = null;
                        try {
                            java.nio.file.Path source = file;
                            if (isVideoContainer(file)) {
                                // mp4/mov — контейнер, а не аудио: отправить его
                                // в /audio/transcriptions как audio/ogg значило
                                // гарантированно получить отказ. Достаём дорожку.
                                extracted = VideoAudio.extract(file).orElse(null);
                                if (extracted == null) {
                                    return "";
                                }
                                source = extracted;
                            }
                            return hearing.listen(source).orElse("");
                        } catch (RuntimeException e) {
                            log.debug("Свой слух не разобрал {}: {}", tag, e.getMessage());
                            return "";
                        } finally {
                            if (extracted != null) {
                                try {
                                    java.nio.file.Files.deleteIfExists(extracted);
                                } catch (java.io.IOException ignored) {
                                }
                            }
                        }
                    })
                    .orElse("");
        }
        if (!described.isBlank()) {
            // в описании уже есть и слова, и всё остальное — расшифровка
            // Telegram повторила бы слова второй раз
            return "[%s heard]: %s\n".formatted(tag, described.strip());
        }
        String transcript = heard(message, tag);
        if (!transcript.isBlank()) {
            return transcript;
        }
        // у видео/анимации звуковой дорожки может не быть вовсе: «звук есть,
        // но не разобрался» — ложный факт для беззвучного ролика
        if ("video".equals(tag)) {
            return "";
        }
        return "[%s]: звук есть, но разобрать его не удалось\n".formatted(tag);
    }

    private static boolean isVideoContainer(java.nio.file.Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".mp4") || name.endsWith(".mov") || name.endsWith(".mkv")
                || name.endsWith(".webm") || name.endsWith(".avi");
    }

    /**
     * Видео описывается покадрово, с отметками времени. Если формат не поддался
     * разбору, зовущий берёт заготовленную Telegram миниатюру: один кадр лучше,
     * чем ничего.
     */
    private String watch(Optional<Integer> fileId) {
        if (fileId.isPresent() && telegram.fileSize(fileId.get()) > MAX_VIDEO_BYTES) {
            // Без описания лучше, чем десять минут загрузки в рендере чата.
            return "";
        }
        return fileId.flatMap(telegram::download)
                .map(file -> {
                    // кэш — ДО декодирования кадров: уже просмотренный ролик
                    // не должен заново разбираться покадрово при каждом
                    // открытии чата
                    String remembered = vision.cachedVideo(file);
                    if (remembered != null) {
                        return remembered;
                    }
                    return vision.describeVideo(VideoFrames.sample(file), context.get(), file);
                })
                .orElse("");
    }

    private String gift(TdApi.MessageGift message) {
        StringBuilder out = new StringBuilder("<gift cost=\"")
                .append(message.gift == null ? 0 : message.gift.starCount).append(" stars\"");
        if (message.text != null && message.text.text != null && !message.text.text.isBlank()) {
            // attr, а не сырой текст: сообщение подарка пишет отправитель,
            // и кавычка в нём ломала бы атрибут, а <> — подделывала разметку
            out.append(" text=\"")
                    .append(ru.rainedev.raine.phone.ControlMarkers.attr(message.text.text))
                    .append('"');
        }
        String looks = message.gift == null ? "" : describeSticker(message.gift.sticker);
        return looks.isBlank()
                ? out.append(" />").toString()
                : out.append(">\n").append(looks.strip()).append("\n</gift>").toString();
    }

    /** Описание стикера по его файлу: без него в списке видно только эмодзи. */
    public String describeSticker(TdApi.Sticker sticker) {
        return sticker == null ? "" : look(fileOf(sticker.sticker), Vision.Kind.STICKER);
    }

    /** Аватарка чата — по ней понятно, с кем разговариваешь. */
    public String describeAvatar(TdApi.ChatPhoto photo) {
        if (photo == null || photo.sizes == null || photo.sizes.length == 0) {
            return "";
        }
        // элементы массивов TDLib бывают null: пропускаем их от конца к началу
        for (int i = photo.sizes.length - 1; i >= 0; i--) {
            if (photo.sizes[i] != null && photo.sizes[i].photo != null) {
                return look(Optional.of(photo.sizes[i].photo.id), Vision.Kind.AVATAR);
            }
        }
        return "";
    }

    private String look(Optional<Integer> fileId, Vision.Kind kind) {
        return fileId.flatMap(telegram::download)
                .map((Path file) -> vision.describe(file, kind, context.get()))
                .orElse("");
    }

    /**
     * Нативные вложения сообщения: все медиа байтами в разговор основной
     * модели. Фото/стикеры/документы-картинки — одним байтовым вложением;
     * видео и анимации — кадрами (тот же разбор, что у описаний, но без
     * текстового посредника); подарок — картинкой стикера. Голосовые сюда
     * не входят: у них нет картинки, звук остаётся расшифровкой.
     * @return вложения в порядке сообщения или пустой список
     */
    public java.util.List<ru.rainedev.raine.llm.Message.Attachment> nativeImages(TdApi.Message message) {
        if (message == null || !vision.nativeVision()) {
            return java.util.List.of();
        }
        return switch (message.content) {
            case TdApi.MessagePhoto photo -> single(nativeOf(largest(photo.photo), Vision.Kind.PHOTO));
            case TdApi.MessageSticker sticker -> sticker.sticker == null ? java.util.List.of()
                    : single(nativeOf(fileOf(sticker.sticker.sticker), Vision.Kind.STICKER));
            case TdApi.MessageGift gift -> gift.gift == null || gift.gift.sticker == null ? java.util.List.of()
                    : single(nativeOf(fileOf(gift.gift.sticker.sticker), Vision.Kind.STICKER));
            case TdApi.MessageVideo video -> video.video == null ? java.util.List.of()
                    : nativeVideo(message, fileOf(video.video.video), thumbnailOf(video.video.thumbnail));
            case TdApi.MessageAnimation animation -> animation.animation == null ? java.util.List.of()
                    : nativeVideo(message, fileOf(animation.animation.animation), thumbnailOf(animation.animation.thumbnail));
            case TdApi.MessageDocument document -> document.document == null ? java.util.List.of()
                    : switch (kindOf(document)) {
                case PHOTO -> single(nativeOf(fileOf(document.document.document), Vision.Kind.PHOTO));
                // документ без медиа-расширения (pdf, mp3, архив): картинка из
                // него — редкость, а полная загрузка большого файла держала
                // открытие чата до таймаута загрузки. Пробуем недолго
                case STICKER -> single(nativeOf(fileOf(document.document.document), Vision.Kind.STICKER,
                        ODD_DOCUMENT_DOWNLOAD));
                case VIDEO -> nativeVideo(message, fileOf(document.document.document),
                        thumbnailOf(document.document.thumbnail));
                default -> java.util.List.of();
            };
            default -> java.util.List.of();
        };
    }

    /** Одно вложение или пусто — для одиночных картинок. */
    private static java.util.List<ru.rainedev.raine.llm.Message.Attachment> single(
            ru.rainedev.raine.llm.Message.Attachment a) {
        return a == null ? java.util.List.of() : java.util.List.of(a);
    }

    /** Кадры видео нативно: декодирование то же, что у описаний, посредника нет.
     *  В каналах — та же экономия, что у текстового пути (watchOrGlance):
     *  один кадр заставки, а не полный покадровый разбор каждого поста. */
    private java.util.List<ru.rainedev.raine.llm.Message.Attachment> nativeVideo(
            TdApi.Message message, Optional<Integer> fileId, Optional<Integer> thumbnail) {
        if (inChannel(message) && !videoInChannels) {
            return thumbnail.flatMap(file -> Optional.ofNullable(nativeOf(Optional.of(file), Vision.Kind.VIDEO)))
                    .map(java.util.List::of).orElse(java.util.List.of());
        }
        // Гигабайтный ролик не должен синхронно качаться и декодироваться:
        // размер узнаём до загрузки, порог — разумный потолок для разговора.
        if (fileId.isPresent()) {
            long size = telegram.fileSize(fileId.get());
            if (size > MAX_VIDEO_BYTES) {
                log.debug("Видео {} байт — слишком большое для покадрового разбора", size);
                return thumbnail.flatMap(file -> Optional.ofNullable(
                                nativeOf(Optional.of(file), Vision.Kind.VIDEO)))
                        .map(java.util.List::of).orElse(java.util.List.of());
            }
        }
        return fileId.flatMap(telegram::download)
                .map(file -> vision.nativeVideoFrames(VideoFrames.sample(file)))
                .orElse(java.util.List.of());
    }

    /** Совместимость: первое нативное вложение сообщения или null. */
    public ru.rainedev.raine.llm.Message.Attachment nativeImage(TdApi.Message message) {
        var all = nativeImages(message);
        return all.isEmpty() ? null : all.get(0);
    }

    private ru.rainedev.raine.llm.Message.Attachment nativeOf(Optional<Integer> fileId, Vision.Kind kind) {
        return nativeOf(fileId, kind, null);
    }

    /** Потолок нативного видео: больше — это уже файл, а не разговор. */
    private static final long MAX_VIDEO_BYTES = 256L * 1024 * 1024;

    /** Сколько ждать документ, который картинкой может оказаться лишь случайно. */
    private static final java.time.Duration ODD_DOCUMENT_DOWNLOAD = java.time.Duration.ofSeconds(15);

    /** @param limit сколько ждать загрузки; null — обычный лимит {@link Telegram#download} */
    private ru.rainedev.raine.llm.Message.Attachment nativeOf(Optional<Integer> fileId, Vision.Kind kind,
                                                               java.time.Duration limit) {
        // размер до чтения: присланное фото в сотни мегабайт не должно
        // уезжать в память целиком (nativeAttachment проверяет уже байты)
        // Размер до загрузки: контакт может прислать «фото» на 2 ГБ, и
        // синхронная загрузка в рендере чата висела бы до таймаута.
        if (limit == null && fileId.isPresent() && telegram.fileSize(fileId.get()) > 20L * 1024 * 1024) {
            log.debug("Вложение {} больше 20 МБ — не скачиваю", fileId.get());
            return null;
        }
        return fileId.flatMap(id -> limit == null ? telegram.download(id) : telegram.download(id, limit))
                .flatMap(file -> {
                    try {
                        if (java.nio.file.Files.size(file) > 20L * 1024 * 1024) {
                            return Optional.empty();
                        }
                        return Optional.ofNullable(vision.nativeAttachment(
                                java.nio.file.Files.readAllBytes(file), kind));
                    } catch (java.io.IOException e) {
                        return Optional.empty();
                    }
                })
                .orElse(null);
    }

    /** Берём самый крупный вариант: мелкий превью модель толком не разглядит. */
    private static Optional<Integer> largest(TdApi.Photo photo) {
        if (photo == null || photo.sizes == null || photo.sizes.length == 0) {
            return Optional.empty();
        }
        for (int i = photo.sizes.length - 1; i >= 0; i--) {
            if (photo.sizes[i] != null && photo.sizes[i].photo != null) {
                return Optional.of(photo.sizes[i].photo.id);
            }
        }
        return Optional.empty();
    }

    private static Optional<Integer> fileOf(TdApi.File file) {
        return file == null ? Optional.empty() : Optional.of(file.id);
    }
}
