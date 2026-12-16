package ru.rainedev.raine.vision;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.prompt.Prompts;

/**
 * Превращает картинку в описание — иначе на присланное фото Raine видит
 * только пометку о том, что фото было.
 * <p>
 * Описания кэшируются рядом: одна и та же картинка попадается в переписке
 * много раз, а смотреть на неё заново стоит денег и времени.
 */
public final class Vision {

    private static final Logger log = LoggerFactory.getLogger(Vision.class);

    /** Больше — почти всегда зря: модель начинает пересказывать саму себя. */
    private static final int MAX_ATTEMPTS = 3;

    /** Столько кадров смотрится одновременно. Больше — очередь у поставщика. */
    private static final int FRAMES_AT_ONCE = 6;

    /**
     * Общий бюджет на все подписи кадров одного ролика. Раньше каждый
     * {@code Future.get()} ждал без предела: один зависший вызов (3 ретрая ×
     * таймаут HTTP) держал разбор минутами, shutdownNow() в finally только
     * после. Теперь бюджет общий — как в MediaAhead.
     */
    private static final java.time.Duration FRAMES_BUDGET = java.time.Duration.ofSeconds(180);

    /** Больше этого файл в память не читаем: присланное собеседником фото —
     *  не повод для OOM. 20 МБ с запасом покрывает снимки с телефонов. */
    private static final long MAX_IMAGE_BYTES = 20L * 1024 * 1024;

    /** Меньше этого — не картинка, а недокачанный файл. */
    private static final int MIN_IMAGE_BYTES = 512;

    /** Больше этого нативное вложение не отправляем — лучше текстовое описание. */
    private static final int MAX_NATIVE_BYTES = 6 * 1024 * 1024;

    /**
     * Экран нельзя ужимать как фото: на капче важна каждая буква. 1280×800
     * проходит как есть, а очень большой экран режется до читаемого размера.
     */
    private static final int SCREEN_MAX_SIDE = 1536;

    /**
     * Поддерживаемые форматы картинок. Всё остальное (tgs-стикеры, lottie,
     * анимированные webp, документы) модель отклоняет с «invalid image data».
     * Проверка стоит до обращения к модели — иначе ошибка уходит в лог и в
     * разговор как будто описание просто пустое.
     */
    static boolean isImage(byte[] content) {
        if (content == null || content.length < 4) {
            return false;
        }
        // gzip (1F 8B): это tgs-стикер (анимированный Lottie), не картинка
        if (content[0] == (byte) 0x1F && content[1] == (byte) 0x8B) {
            return false;
        }
        // PNG: 89 50 4E 47
        if (content[0] == (byte) 0x89 && content[1] == 'P'
                && content[2] == 'N' && content[3] == 'G') {
            return true;
        }
        // JPEG: FF D8 FF
        if (content[0] == (byte) 0xFF && content[1] == (byte) 0xD8
                && content[2] == (byte) 0xFF) {
            return true;
        }
        // GIF: 47 49 46 38
        if (content[0] == 'G' && content[1] == 'I'
                && content[2] == 'F' && content[3] == '8') {
            return true;
        }
        // WebP: RIFF....WEBP
        if (content.length >= 12
                && content[0] == 'R' && content[1] == 'I'
                && content[2] == 'F' && content[3] == 'F'
                && content[8] == 'W' && content[9] == 'E'
                && content[10] == 'B' && content[11] == 'P') {
            return true;
        }
        // BMP: 42 4D
        if (content[0] == 'B' && content[1] == 'M') {
            return true;
        }
        return false;
    }

    /**
     * Отказ смотреть — не описание. Беда в том, что он непустой и потому шёл
     * дальше как обычный ответ: оседал в кэше навсегда (значит, картинку уже
     * никогда не переспросят), уходил в разговор как увиденное и попадал
     * в дневник. Из одной такой записи она вывела, что не умеет смотреть видео.
     * <p>
     * Смотрим только начало ответа: описание начинается с заголовка, а отказ —
     * сразу с извинения. Иначе «I can't» внутри подписи к картинке считалось бы
     * отказом, и настоящее описание пропадало бы.
     */
    private static final java.util.regex.Pattern REFUSAL = java.util.regex.Pattern.compile(
            "^\\W*(?:i(?:'m| am)?\\s+(?:sorry|unable|afraid)|i\\s+can(?:'t|not)|sorry[,.]|as an ai"
                    + "|извини|прост(?:и|ите)|я не могу|не могу (?:помочь|описать))",
            // UNICODE_CASE обязателен: без него регистр сворачивается только у
            // ASCII, и «Я не могу» с заглавной проходит мимо отказа — оседает в
            // кэше навсегда вместо настоящего описания
            java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

    /** Что смотрим. От этого зависит и промпт, и какой моделью. */
    public enum Kind {
        /** Присланное фото — важно разглядеть, берём основную модель. */
        PHOTO("photo", "photo_to_text.md", false),
        /** Стикер — достаточно понять смысл, хватит дешёвой. */
        STICKER("sticker", "sticker_to_text.md", true),
        /** Аватарка — понять, с кем говоришь. */
        AVATAR("chat_photo", "photo_to_text.md", true),
        /** Один кадр видео: подпись короткая, кадров много. */
        VIDEO("video", "video_frame_to_text.md", true),
        /**
         * Экран браузера: нужен точный текст и подсказка, что нажимать, а не
         * художественное описание фотографии. Поэтому основная модель и
         * отдельный промпт — на капче нельзя позволить себе «примерно».
         */
        SCREEN("screen", "screen_to_text.md", false);

        private final String tag;
        private final String prompt;
        private final boolean cheap;

        Kind(String tag, String prompt, boolean cheap) {
            this.tag = tag;
            this.prompt = prompt;
            this.cheap = cheap;
        }
    }

    private final LlmClient llm;
    private final Prompts prompts;
    private final Path cacheDir;
    private final String mainModel;
    private final String cheapModel;
    private final String characterName;
    /**
     * Нативное зрение: картинка уходит байтами прямо в разговор основной
     * модели, без промежуточного текстового описания. Включается, когда
     * vision_model пуст (главная модель смотрит сама); у видео и экранов
     * нативность не применима — там нужен разбор по кадрам/точности.
     */
    private final boolean nativeVision;

    /** Слух подключается отдельно: без него видео остаётся немым. */
    private ru.rainedev.raine.speech.SpeechToText hearing;

    public Vision(LlmClient llm, Prompts prompts, Path cacheDir,
                  String mainModel, String cheapModel, String characterName) {
        this(llm, prompts, cacheDir, mainModel, cheapModel, characterName, false);
    }

    public Vision(LlmClient llm, Prompts prompts, Path cacheDir,
                  String mainModel, String cheapModel, String characterName, boolean nativeVision) {
        this.llm = llm;
        this.prompts = prompts;
        this.cacheDir = cacheDir;
        this.mainModel = mainModel;
        // пустая дешёвая = смотреть должна та же модель, что и разговаривает
        this.cheapModel = cheapModel == null || cheapModel.isBlank() ? mainModel : cheapModel;
        this.characterName = characterName;
        this.nativeVision = nativeVision;
    }

    /** Включено ли нативное зрение (картинка байтами в разговор, без описания). */
    public boolean nativeVision() {
        return nativeVision;
    }

    public void hearing(ru.rainedev.raine.speech.SpeechToText hearing) {
        this.hearing = hearing;
    }

    /**
     * Байты картинки для нативного вложения в разговор: уменьшенные тем же
     * fit(), что и описание, но без обращения к модели. Null — не картинка
     * или нативность выключена; вызывающий тогда идёт обычным описанием.
     */
    public ru.rainedev.raine.llm.Message.Attachment nativeAttachment(byte[] image, Kind kind) {
        if (!nativeVision || image == null) {
            return null;
        }
        int minimumBytes = kind == Kind.SCREEN ? 64 : MIN_IMAGE_BYTES;
        if (image.length < minimumBytes || !isImage(image)) {
            return null;
        }
        byte[] fitted = fit(image, kind);
        if (fitted.length > MAX_NATIVE_BYTES) {
            // WebP ImageIO не читает: fit() вернул исходные байты, и в чат
            // ушло бы до 27 МБ base64 — провайдер отвечает 400/413.
            log.debug("Нативное вложение {} байт — слишком большое, отдаю описанием", fitted.length);
            return null;
        }
        return new ru.rainedev.raine.llm.Message.Attachment(mimeOf(fitted), fitted);
    }

    /**
     * Кадры видео как нативные вложения: те же JPEG, что описываются текстом,
     * но байтами в разговор. Аудио-дорожка при этом остаётся текстовой
     * расшифровкой (голосовые и так не нативны — только медиа).
     * @return вложения в порядке кадров или пустой список
     */
    public java.util.List<ru.rainedev.raine.llm.Message.Attachment> nativeVideoFrames(
            java.util.List<VideoFrames.Frame> frames) {
        if (!nativeVision || frames == null || frames.isEmpty()) {
            return java.util.List.of();
        }
        java.util.List<ru.rainedev.raine.llm.Message.Attachment> out = new java.util.ArrayList<>();
        for (VideoFrames.Frame f : frames) {
            out.add(new ru.rainedev.raine.llm.Message.Attachment("image/jpeg", f.jpeg(),
                    "Кадр " + VideoFrames.timestamp(f.from()) + "–" + VideoFrames.timestamp(f.to())));
        }
        return java.util.List.copyOf(out);
    }

    /** Звук видео текстом — тот же анализ, что у описаний, но без кадров. */
    public java.util.Optional<String> heardVideoTrack(java.nio.file.Path file) {
        return heard(file);
    }

    private static String mimeOf(byte[] image) {
        if (image.length >= 3 && image[0] == (byte) 0xFF && image[1] == (byte) 0xD8) {
            return "image/jpeg";
        }
        if (image.length >= 4 && image[0] == (byte) 0x89 && image[1] == 'P') {
            return "image/png";
        }
        if (image.length >= 12 && image[0] == 'R' && image[1] == 'I') {
            return "image/webp";
        }
        if (image.length >= 4 && image[0] == 'G' && image[1] == 'I') {
            return "image/gif";
        }
        // BMP isImage() принимает, а ветки для него не было: байты уходили
        // как image/png, и шлюз либо отвергал вложение, либо декодировал мусор
        if (image.length >= 2 && image[0] == 'B' && image[1] == 'M') {
            return "image/bmp";
        }
        return "image/png";
    }

    /**
     * Описывает уже готовые байты картинки. Кэша здесь нет: у таких байтов
     * нет файла, по которому их можно было бы узнать в следующий раз.
     */
    public String describe(byte[] image, Kind kind, List<Message> context) {
        // не-картинка (tgs, недокачанный файл) отсекается здесь же, чтобы не
        // тратить обращение к модели и не получать 400 «invalid image data».
        // Для экрана порог ниже: скриншот маленькой капчи может быть совсем
        // небольшим, но это всё равно настоящий PNG.
        int minimumBytes = kind == Kind.SCREEN ? 64 : MIN_IMAGE_BYTES;
        if (image == null || image.length < minimumBytes || !isImage(image)) {
            log.debug("Байты не похожи на картинку ({} байт), пропускаю", image == null ? 0 : image.length);
            return "";
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            // На последней попытке дешёвую модель сменяет основная: для капчи
            // и экрана это ещё важнее, чем для стикера — там нужна точность.
            String model = kind.cheap && attempt < MAX_ATTEMPTS ? cheapModel : mainModel;
            try {
                String description = llm.describeImage(model, prompts.load(kind.prompt),
                        buildContext(kind, context), fit(image, kind));
                if (refusal(description)) {
                    log.info("Смотреть отказались ({}), попытка {} из {}: {}", model, attempt, MAX_ATTEMPTS,
                            description.strip().lines().findFirst().orElse(""));
                    continue;
                }
                if (description != null && !description.isBlank()) {
                    return wrap(kind, description.strip());
                }
                log.debug("Пустое описание, попытка {} из {}", attempt, MAX_ATTEMPTS);
            } catch (RuntimeException e) {
                // транзиентная ошибка сети не должна обрывать все попытки:
                // цикл MAX_ATTEMPTS для того и написан
                log.warn("Не удалось разглядеть кадры (попытка {}): {}", attempt, e.getMessage());
                if (attempt == MAX_ATTEMPTS) return "";
            }
        }
        return "";
    }

    /**
     * Видео описывается покадрово, и каждая подпись помечена своим временем.
     * Склеить кадры в одну картинку было бы дешевле, но тогда пропадает
     * главное: что было раньше, а что позже. «Сначала показывает кота, потом
     * роняет чашку» — это уже рассказ, а не набор картинок.
     *
     * @return размеченная лента подписей или пустая строка
     */
    public String describeVideo(List<VideoFrames.Frame> frames, List<Message> context) {
        return describeVideo(frames, context, null);
    }

    /**
     * Уже смотрела этот ролик? Тогда кадры можно не декодировать вовсе.
     * Вызывающий проверяет это ДО VideoFrames.sample: иначе кэш экономил
     * только сеть, а самое дорогое — покадровое декодирование — всё равно
     * повторялось при каждом открытии чата.
     */
    public String cachedVideo(Path file) {
        if (file == null) {
            return null;
        }
        String remembered = fromCache(videoCacheKey(file));
        if (remembered != null) {
            log.debug("Видео {} уже смотрела", file.getFileName());
        }
        return remembered;
    }

    /**
     * @param file сам файл — из него слышно звук. Без него видео немое
     */
    public String describeVideo(List<VideoFrames.Frame> frames, List<Message> context, java.nio.file.Path file) {
        // разбор ролика — это шестнадцать обращений к зрению плюс расшифровка
        // звука; повторять их при каждом открытии чата непозволительно дорого
        Path cacheKey = videoCacheKey(file);
        if (cacheKey != null) {
            String remembered = fromCache(cacheKey);
            if (remembered != null) {
                log.debug("Видео {} уже смотрела", file.getFileName());
                return remembered;
            }
        }
        if (frames.isEmpty()) {
            // картинку разобрать не вышло, но в звуке может быть всё главное
            String onlySound = heard(file)
                    .map(speech -> "<video transcription>\n<f track=\"audio\">\n" + speech
                            + "\n</f>\n</video transcription>\n")
                    .orElse("");
            if (!onlySound.isEmpty() && file != null) {
                toCache(cacheKey, onlySound);
            }
            return onlySound;
        }
        String prompt = prompts.load(Kind.VIDEO.prompt);
        String situation = buildContext(Kind.VIDEO, context);

        // кадры смотрятся одновременно: ответ по каждому идёт полминуты, и по
        // очереди шестнадцать кадров — это десять минут молчания на один ролик.
        // Порядок при этом сохраняется, иначе лента времени перестанет быть лентой
        List<String> captions;
        // shutdownNow в finally, а не try-with-resources: close() ждёт все
        // задачи, и один зависший кадр держал бы разбор ролика без предела
        var pool = java.util.concurrent.Executors.newFixedThreadPool(FRAMES_AT_ONCE,
                Thread.ofVirtual().name("raine-frame-", 0).factory());
        try {
            List<java.util.concurrent.Future<String>> pending = frames.stream()
                    .map(frame -> pool.submit(() -> captionOf(frame, prompt, situation)))
                    .toList();
            long deadlineNanos = System.nanoTime() + FRAMES_BUDGET.toNanos();
            captions = pending.stream()
                    .map(future -> Vision.quietly(future, deadlineNanos))
                    .toList();
        } finally {
            pool.shutdownNow();
        }

        StringBuilder timeline = new StringBuilder();
        for (int i = 0; i < frames.size(); i++) {
            if (captions.get(i).isEmpty()) {
                continue;
            }
            VideoFrames.Frame frame = frames.get(i);
            timeline.append("<f from=\"").append(VideoFrames.timestamp(frame.from()))
                    .append("\" to=\"").append(VideoFrames.timestamp(frame.to())).append("\">\n")
                    .append(captions.get(i)).append("\n</f>\n");
        }
        java.util.Optional<String> speech = heard(file);
        if (timeline.isEmpty()) {
            // звук может быть единственным, что удалось разобрать; расшифровка
            // стоила STT-вызова — кэшируем, как это делает ветка без кадров,
            // иначе каждое повторное «посмотреть» гоняло бы её заново
            String described = speech.map(text -> "<video transcription>\n<f track=\"audio\">\n" + text
                    + "\n</f>\n</video transcription>\n").orElse("");
            if (file != null && !described.isEmpty()) {
                toCache(cacheKey, described);
            }
            return described;
        }
        speech.ifPresent(text ->
                timeline.append("<f track=\"audio\">\n").append(text).append("\n</f>\n"));
        log.info("Просмотрено кадров: {}", frames.size());
        // Не все кадры успели/смогли: кэшировать частичную ленту как
        // «досмотренное видео» нельзя, иначе таймаут навсегда лишит ролик
        // полного описания.
        boolean complete = frames.isEmpty()
                || captions.stream().noneMatch(String::isEmpty);
        String instruction = complete
                ? "You finished watching this video and should acknowledge its contents shown above."
                : "You watched the frames shown above; the rest of the video wasn't described.";
        String described = "<video transcription instructions=\"" + instruction + "\">\n" + timeline
                + "</video transcription>\n";
        if (file != null && complete) {
            toCache(cacheKey, described);
        }
        return described;
    }

    /**
     * В ролике половина смысла обычно в звуке: без него «человек что-то говорит
     * в камеру» — это всё, что она узнает.
     */
    private java.util.Optional<String> heard(java.nio.file.Path file) {
        if (file == null || hearing == null || !hearing.isAvailable()) {
            return java.util.Optional.empty();
        }
        java.util.Optional<java.nio.file.Path> audio = VideoAudio.extract(file);
        if (audio.isEmpty()) {
            return java.util.Optional.empty();
        }
        try {
            java.util.Optional<String> speech = hearing.listen(audio.get());
            speech.ifPresent(text -> log.info("Услышано в видео: {}", text));
            return speech;
        } finally {
            try {
                java.nio.file.Files.deleteIfExists(audio.get());
            } catch (java.io.IOException e) {
                log.debug("Временная дорожка не удалилась: {}", e.getMessage());
            }
        }
    }

    /** Ждёт подпись, но не дольше общего бюджета ролика; истёкший — пустой. */
    private static String quietly(java.util.concurrent.Future<String> caption, long deadlineNanos) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            // Уже готовую подпись не выбрасываем: бюджет истёк на медленном
            // кадре, а эти оплаченные ответы просто ждали очереди.
            if (caption.isDone() && !caption.isCancelled()) {
                try {
                    String ready = caption.get();
                    return ready == null ? "" : ready;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException | java.util.concurrent.ExecutionException ignored) {
                    // ниже — обычный пустой результат
                }
            }
            caption.cancel(true);
            return "";
        }
        try {
            return caption.get(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            caption.cancel(true);
            log.debug("Кадр без подписи за общий бюджет кадров");
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            caption.cancel(true);
            return "";
        } catch (java.util.concurrent.ExecutionException e) {
            log.debug("Кадр без подписи: {}", e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
            return "";
        }
    }

    private String captionOf(VideoFrames.Frame frame, String prompt, String situation) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                // на последней попытке дешёвую модель сменяет основная — как
                // в describe(): иначе отказ дешёвой опустошал всю ленту кадров
                String model = attempt < MAX_ATTEMPTS ? cheapModel : mainModel;
                String caption = llm.describeImage(model, prompt, situation, Downscale.toFit(frame.jpeg()));
                if (refusal(caption)) {
                    // кадр без подписи выпадет из ленты времени, и это честнее
                    // извинения, выданного за увиденное
                    log.debug("Кадр на {} с смотреть отказались, попытка {}", frame.from(), attempt);
                    continue;
                }
                if (caption != null && !caption.isBlank()) {
                    return caption.strip();
                }
                // пустой ответ обычно значит, что модель захлебнулась рассуждениями
                log.debug("Пустая подпись к кадру на {} с, попытка {}", frame.from(), attempt);
            } catch (RuntimeException e) {
                log.warn("Кадр на {} с не разглядеть (попытка {} из {}): {}",
                        frame.from(), attempt, MAX_ATTEMPTS, e.getMessage());
                // транзиентная ошибка сети не должна обрывать все попытки,
                // как в describe(): на последней — сдаёмся
                if (attempt == MAX_ATTEMPTS) {
                    return "";
                }
            }
        }
        return "";
    }

    /**
     * @param context последние сообщения — без них модель описывает картинку
     *                вообще, а не применительно к разговору
     * @return размеченное описание или пустая строка, если посмотреть не вышло
     */
    public String describe(Path file, Kind kind, List<Message> context) {
        byte[] image;
        try {
            // размер проверяем ДО чтения: readAllBytes на присланном файле —
            // прямой путь к OOM, а ImageIO ниже декодирует весь растр ещё до
            // ужимания. Файл больше лимита не смотрим вовсе.
            long size = Files.size(file);
            if (size > MAX_IMAGE_BYTES) {
                log.info("Файл {} великоват ({} байт) — смотреть не буду", file.getFileName(), size);
                return "";
            }
            try (var in = Files.newInputStream(file)) {
                image = in.readNBytes((int) MAX_IMAGE_BYTES + 1);
            }
            if (image.length > MAX_IMAGE_BYTES) return "";
        } catch (IOException e) {
            log.warn("Не удалось прочитать {}: {}", file.getFileName(), e.getMessage());
            return "";
        }
        // пустой файл Telegram отдаёт, когда вложение ещё не скачалось. Модель
        // на это отвечает «картинки нет», и эта фраза уходит в разговор как
        // описание — лучше промолчать
        if (image.length < MIN_IMAGE_BYTES) {
            log.info("Файл {} пуст ({} байт) — смотреть нечего", file.getFileName(), image.length);
            return "";
        }
        // tgs, lottie и прочая не-картинка: модель отклоняет с 400 и ошибкой
        // «invalid image data». Лучше отсечь до запроса — и в лог написать
        // понятно, а не как «не удалось разглядеть»
        if (!isImage(image)) {
            String name = file.getFileName().toString();
            log.debug("Файл {} — не картинка (tgs/анимация/неизвестный формат), пропускаю", name);
            return "";
        }

        // Ключ относится к отправленным байтам. За время ответа модели
        // файл с тем же именем может смениться или исчезнуть.
        Path cacheKey = cacheFor(kind, sha256().digest(image));
        String cached = fromCache(cacheKey);
        if (cached != null) return wrap(kind, cached);

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            // на последней попытке дешёвую модель сменяет основная: дешёвая
            // отказывается заметно чаще, а переспрашивать её тем же самым —
            // получать тот же отказ
            String model = kind.cheap && attempt < MAX_ATTEMPTS ? cheapModel : mainModel;
            try {
                String description = llm.describeImage(model, prompts.load(kind.prompt),
                        buildContext(kind, context), fit(image, kind));
                if (refusal(description)) {
                    // в кэш не кладём: иначе отказ станет вечным описанием картинки
                    log.info("Смотреть отказались ({}), попытка {} из {}: {}", model, attempt, MAX_ATTEMPTS,
                            description.strip().lines().findFirst().orElse(""));
                    continue;
                }
                if (description != null && !description.isBlank()) {
                    toCache(cacheKey, description.strip());
                    log.info("Разглядела {}: {}", kind.tag, description.strip().lines().findFirst().orElse(""));
                    return wrap(kind, description.strip());
                }
                // пустой ответ обычно значит, что модель захлебнулась рассуждениями
                log.debug("Пустое описание, попытка {} из {}", attempt, MAX_ATTEMPTS);
            } catch (RuntimeException e) {
                log.warn("Не удалось разглядеть {} (попытка {} из {}): {}",
                        file.getFileName(), attempt, MAX_ATTEMPTS, e.getMessage());
                // транзиентная ошибка сети не должна обрывать все попытки:
                // цикл MAX_ATTEMPTS для того и написан
                if (attempt == MAX_ATTEMPTS) return "";
            }
        }
        return "";
    }

    /** Экран сохраняет больше деталей, чем фото: капча не любит уменьшения. */
    private static byte[] fit(byte[] image, Kind kind) {
        return Downscale.toFit(image, kind == Kind.SCREEN ? SCREEN_MAX_SIDE : Downscale.MAX_SIDE);
    }

    /**
     * Модель смотрит не в пустоту: ей даётся собственная внешность Raine, чтобы
     * она узнавала её на фото, и текущий разговор — чтобы описание было к месту.
     * Для экрана важнее видимый текст, предупреждения и состояние элементов.
     */
    private String buildContext(Kind kind, List<Message> context) {
        StringBuilder out = new StringBuilder("<context>\n");
        if (kind != Kind.SCREEN) {
            out.append("<character name=\"").append(characterName).append("\">\n")
                    .append(prompts.load("character_appearance.md"))
                    .append("\n</character>\n");
        }
        if (context != null) {
            // Весь разговор целиком: описание должно понимать, о чём речь,
            // а не догадываться по обрывку из последних реплик.
            for (Message message : context) {
                String content = message.content();
                if (content == null || content.isBlank()) {
                    continue;
                }
                out.append("<context_item>\n").append(content).append("\n</context_item>\n");
            }
        }
        out.append("</context>\n\n");
        return out.append(kind == Kind.SCREEN
                ? "Describe this browser screen. Transcribe visible instructions and errors, "
                        + "identify ordinary controls, overlays and interactive verification widgets, and flag uncertainty. "
                        + "The browser agent must decide and act autonomously with its ordinary controls; if it cannot complete "
                        + "a state, report exactly what is visible and what action failed."
                : "Describe the photo.").toString();
    }

    /**
     * @return правда, если модель не посмотрела, а извинилась
     */
    static boolean refusal(String answer) {
        return answer != null && REFUSAL.matcher(answer.strip()).find();
    }

    private static String wrap(Kind kind, String description) {
        return "<%s description>\n%s\n</%s>\n".formatted(kind.tag, description, kind.tag);
    }

    private String fromCache(Path cached) {
        if (cached == null || !Files.isRegularFile(cached, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            String text = Files.readString(cached);
            return text.isBlank() || refusal(text) ? null : text;
        } catch (IOException e) {
            return null;
        }
    }

    /** Сколько файлов описаний держать: кэш копился месяцами без предела. */
    private static final int MAX_CACHE_FILES = 5000;
    /** Как часто чистить — счётчик вместо таймера: дешёво и без фоновых потоков. */
    private final java.util.concurrent.atomic.AtomicInteger writesSinceCleanup =
            new java.util.concurrent.atomic.AtomicInteger();

    private void toCache(Path cached, String description) {
        if (cached == null) return;
        try {
            Files.createDirectories(cacheDir);
            ru.rainedev.raine.storage.AtomicFiles.writeString(cached, description);
            cleanupCache();
        } catch (IOException e) {
            log.debug("Описание не сохранилось в кэш: {}", e.getMessage());
        }
    }

    /** Раз в 200 записей срезает кэш до лимита, удаляя самые старые файлы. */
    private void cleanupCache() {
        if (writesSinceCleanup.updateAndGet(n -> (n + 1) % 200) == 0) trimCache(MAX_CACHE_FILES);
    }

    private static final java.util.regex.Pattern CACHE_NAME = java.util.regex.Pattern.compile(
            java.util.Arrays.stream(Kind.values()).map(kind -> kind.tag)
                    .collect(java.util.stream.Collectors.joining("|", "(?:", ")-[0-9a-f]{64}\\.md")));

    void trimCache(int limit) {
        try (var files = Files.list(cacheDir)) {
            var all = new java.util.ArrayList<Object[]>();
            // только свои .md: под верхнюю границу не должны попадать ни
            // недописанные AtomicFiles-времянки (.raine-*.tmp), ни мусор
            files.filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && CACHE_NAME.matcher(p.getFileName().toString()).matches()).forEach(p -> {
                try {
                    all.add(new Object[]{Files.getLastModifiedTime(p).toMillis(), p});
                } catch (IOException e) {
                    all.add(new Object[]{0L, p});
                }
            });
            all.sort(java.util.Comparator.comparingLong(a -> (Long) a[0]));
            int excess = all.size() - Math.max(0, limit);
            for (int i = 0; i < excess; i++) {
                try {
                    Files.deleteIfExists((Path) all.get(i)[1]);
                } catch (IOException ignored) {
                    // занятый файл просто останется до следующей чистки
                }
            }
            if (excess > 0) {
                log.debug("Кэш описаний подрезан на {} файлов", excess);
            }
        } catch (IOException e) {
            log.debug("Чистка кэша описаний не удалась: {}", e.getMessage());
        }
    }

    private Path videoCacheKey(Path file) {
        if (file == null) return null;
        var digest = sha256();
        try (var in = new java.security.DigestInputStream(Files.newInputStream(file), digest)) {
            in.transferTo(java.io.OutputStream.nullOutputStream());
            return cacheFor(Kind.VIDEO, digest.digest());
        } catch (IOException e) {
            return null;
        }
    }

    private Path cacheFor(Kind kind, byte[] hash) {
        return cacheDir.resolve(kind.tag + "-" + java.util.HexFormat.of().formatHex(hash) + ".md");
    }

    private static java.security.MessageDigest sha256() {
        try {
            return java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
