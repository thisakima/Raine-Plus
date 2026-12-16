package ru.rainedev.raine.config;

import java.nio.file.Path;

/**
 * Настройки бота: только доступы, адреса, файлы и личность.
 * <p>
 * Поведение здесь больше не задаётся: ни времени сна, ни лимитов шагов,
 * ни порогов памяти, ни ритма дня. Всё это — внутренние константы кода
 * (предохранители цены и контекста), а решения о сне, отдыхе и действиях
 * принимает сама модель. Файл читается как раньше; старые поведенческие
 * ключи в нём игнорируются (и не возвращаются обратно при sync).
 * <p>
 * Каждая настройка объявляется вместе с пояснением: недостающие дописываются
 * в файл при запуске, так что после обновления видно, что появилось нового.
 */
public record Config(
        int apiId,
        String apiHash,
        String phone,
        Path sessionDir,
        Path promptsDir,
        Path diaryDir,
        Path workingMemoryFile,
        Vision vision,
        Voice voice,
        Hearing hearing,
        Camera camera,
        Llm llm,
        Embedding embedding,
        Character character,
        Around around,
        Browser browser
) {

    public record Llm(String baseUrl, String model, String apiKey, double temperature) {
        /**
         * Ключи модели: несколько можно задать через запятую в llm_api_key.
         * Первый — основной; при отказе по балансу или доступу клиент сам
         * переключится на следующий.
         */
        public java.util.List<String> apiKeys() {
            // пустой ключ — «без авторизации» (локальная модель/тест); в
            // рабочем конфиге require всё равно не пропустит пустое значение
            if (apiKey == null || apiKey.isBlank()) {
                return java.util.List.of("");
            }
            return splitKeys(apiKey, "llm_api_key");
        }
    }

    /**
     * Несколько ключей в одной настройке: через запятую, точку с запятой или
     * пробел. Повторы убираются с сохранением порядка: один и тот же ключ,
     * вписанный дважды, не должен получать второй шанс.
     */
    static java.util.List<String> splitKeys(String raw, String setting) {
        var keys = new java.util.LinkedHashSet<String>();
        if (raw != null) {
            for (String part : raw.split("[,;\\s]+")) {
                String key = part.strip();
                if (!key.isEmpty()) {
                    keys.add(key);
                }
            }
        }
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("Настройка " + setting + " не содержит ключей");
        }
        return java.util.List.copyOf(keys);
    }

    /**
     * Векторы памяти. По умолчанию — эндпоинт модели, но можно указать
     * локальный: Ollama и любой OpenAI-совместимый сервер отдают /embeddings
     * тем же форматом.
     *
     * @param baseUrl адрес эмбеддингов; пусто — адрес модели
     * @param apiKey ключ эмбеддингов; пусто — без ключа; можно несколько через запятую
     * @param model название модели
     */
    public record Embedding(String baseUrl, String apiKey, String model) {
        /** Ключи эмбеддингов: пусто — без ключа, иначе можно несколько через запятую. */
        public java.util.List<String> apiKeys() {
            if (apiKey == null || apiKey.isBlank()) {
                return java.util.List.of("");
            }
            return splitKeys(apiKey, "embedding_api_key");
        }
    }

    /** Модели зрения. Дешёвая для потокового — стикеры и аватарки, основная
     *  для того, что важно разглядеть. Глубина разбора вложений — константа ChatScreen. */
    public record Vision(boolean enabled, String model, String cheapModel, String baseUrl, String apiKey,
                         Path cacheDir) {
        /** Отдельный провайдер наследует только основной ключ, как синтез и слух. */
        public Llm provider(Llm main) {
            if (baseUrl.isBlank() && apiKey.isBlank()) return main;
            return new Llm(baseUrl.isBlank() ? main.baseUrl() : baseUrl,
                    model.isBlank() ? main.model() : model,
                    apiKey.isBlank() ? main.apiKeys().getFirst() : apiKey, main.temperature());
        }
    }

    /** Место для погоды. Время суток и сцена — факты, а не расписание. */
    public record Around(double latitude, double longitude) {}

    /**
     * Синтез речи для голосовых сообщений.
     * @param provider чем синтезируется: openai (совместимый эндпоинт) или fish
     * @param format   в каком формате просим звук: pcm, wav, mp3 или opus
     * @param voice    голос: для openai — имя, для fish — reference_id
     
     */
    public record Voice(boolean enabled, String provider, String format, String baseUrl, String apiKey,
                        String model, String voice, String language, double speed, int sampleRate, int bitrate,
                        Path directory) {
        public Voice {
            if (!"openai".equalsIgnoreCase(provider) && !"fish".equalsIgnoreCase(provider)) {
                throw new IllegalArgumentException(
                        "Неизвестный синтез речи '" + provider + "' — бывает openai или fish");
            }
            if (!"pcm".equalsIgnoreCase(format) && !"wav".equalsIgnoreCase(format)
                    && !"mp3".equalsIgnoreCase(format) && !"opus".equalsIgnoreCase(format)) {
                throw new IllegalArgumentException(
                        "Неизвестный формат синтеза '" + format + "' — бывает pcm, wav, mp3 или opus");
            }
            // кодек Opus поднимается только на этих частотах: без проверки
            // «естественное» значение вроде 44100 убивало бы каждый голосовой
            if (sampleRate != 8000 && sampleRate != 12000 && sampleRate != 16000
                    && sampleRate != 24000 && sampleRate != 48000) {
                throw new IllegalArgumentException(
                        "voice_sample_rate=" + sampleRate + " не поддерживается кодеком — "
                                + "бывает 8000, 12000, 16000, 24000 или 48000");
            }
        }
    }

    /**
     * Слух: расшифровка звуковой дорожки видео. Голосовые и кружки
     * расшифровывает сам Telegram за премиум, а обычное видео — нет.
     */
    public record Hearing(boolean enabled, String baseUrl, String apiKey, String model, String language) {}

    /** Генерация снимков. Попытки и ожидание очереди — внутренние константы клиента. */
    public record Camera(boolean enabled, String baseUrl, String apiKey, java.util.List<String> models,
                          Path gallery, String referenceImage) {}

    /** Значения, подставляемые в промпты вместо ${CHARACTER_NAME} и прочих.
     *
     * @param surname  фамилия; пусто — без фамилии
     * @param birthday день рождения в формате ГГГГ-ММ-ДД; пусто — не упоминается */
    public record Character(String name, String surname, String nickname, String birthday) {
        /** Совместимость со старыми вызовами: (имя, ник). Порядок аргументов
         *  совпадает с каноническим (name, surname, nickname, birthday) только
         *  для двухаргументного вида; ТРЁХаргументной формы здесь намеренно
         *  нет — прежняя (name, nickname, surname) молча меняла местами
         *  фамилию и ник для любого, кто шёл по порядку компонентов рекорда. */
        public Character(String name, String nickname) {
            this(name, "", nickname, "");
        }

        /** Полное имя: «Имя Фамилия», если фамилия задана. */
        public String fullName() {
            return surname == null || surname.isBlank() ? name : name + " " + surname;
        }
    }

    /**
     * Тело для браузера: антидетект-Camoufox, поднимаемый Python-мостом.
     * Профиль постоянный — в нём остаются входы на сайты, так что логиниться
     * заново после перезапуска не нужно. Остальное (окно, снимки, громкость)
     * — внутренние решения запуска, конфигом больше не задаётся.
     */
    public record Browser(boolean enabled, Path profileDir, String locale,
                          String timezone, String userAgent,
                          int xvfbDisplay, String firefoxLibraryDir) {
    }

    private static final Path DEFAULT_FILE = Path.of("config.properties");

    public static Path defaultFile() {
        return DEFAULT_FILE;
    }

    public static Config load() {
        return load(DEFAULT_FILE);
    }

    /**
     * Старые поведенческие ключи: регистрируются как внешние (ignored),
     * чтобы живой конфиг не шумел «неизвестная настройка» и запуск не падал.
     * Sync их не дописывает (fallback null) и не трогает строки файла.
     */
    private static final String[] LEGACY_IGNORED = {
            "diary_injection_max_length", "diary_plagiarism_threshold",
            "diary_min_relatedness", "diary_consolidation_length",
            "vision_recent_messages", "vision_video_in_channels",
            "camera_max_trials", "camera_queue_minutes",
            "context_token_limit", "moment_max_steps",
            "sleep_consolidation", "sleep_consolidation_minutes",
            "sleep_consolidation_max_requests", "sleep_consolidation_max_tokens",
            "night_sleep", "night_bedtime_from", "night_bedtime_to",
            "night_wake_from", "night_wake_to",
            "around_enabled", "offline_life", "llm_transcript",
            "chat_max_history_length",
            "browser_headless", "browser_viewport_width", "browser_viewport_height",
            "browser_screenshots", "browser_pixel_coordinates", "browser_volume_scale",
            // поиск убран из проекта (искать она ходит браузером), но ключи
            // остались в старых конфигах: не пугаем «опечаткой» на каждом старте
            "web_search_url", "web_search_key", "web_search_provider",
            // не читается и не будет: пароль 2FA вводится в консоль при первом входе.
            // Ключ в старых файлах терпим молча, чтобы не пугать «опечаткой»
            "two_fa_password",
    };

    public static Config load(Path file) {
        return load(file, true);
    }

    /**
     * @param sync дописывать ли недостающие ключи в файл. Наблюдатель за
     *             конфигом обязан читать без записи: иначе удалённая строка
     *             возвращается, а смена mtime отбрасывает только что
     *             прочитанную правку.
     */
    public static Config load(Path file, boolean sync) {
        Settings s = Settings.read(file);
        // These values are read by call_bridge.py from the same properties
        // file, not by Java. Register them without changing or rewriting them.
        s.external("call_vad_silence");
        s.external("call_llm_max_tokens");
        for (String legacy : LEGACY_IGNORED) {
            s.external(legacy);
        }
        // адрес и ключ модели — по умолчанию у синтеза речи и распознавания
        // (у векторов свой ключ и своё правило: пусто — без ключа)
        String llmBaseUrl = s.require("llm_base_url", "адрес модели");
        String llmApiKey = s.require("llm_api_key", "ключ модели");
        // несколько ключей через запятую: первый — основной, его наследуют
        // синтез, слух и отдельный провайдер зрения, когда у них нет своего
        String llmPrimaryKey = splitKeys(llmApiKey, "llm_api_key").getFirst();
        // api_id — число; без обёртки опечатка в конфиге валила запуск сырым
        // NumberFormatException без единого слова о том, какая настройка виновата
        int apiId;
        String apiIdRaw = s.require("api_id", "идентификатор приложения с my.telegram.org").strip();
        try {
            apiId = Integer.parseInt(apiIdRaw);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Настройка api_id должна быть числом, а задано \""
                    + apiIdRaw + "\"", e);
        }
        Config config = new Config(
                apiId,
                s.require("api_hash", "ключ приложения с my.telegram.org"),
                s.require("phone", "номер телефона учётной записи в международном формате"),
                s.path("session_dir", "session", "где хранится сессия Telegram"),
                s.path("prompts_dir", "prompts", "папка с промптами"),
                s.path("diary_dir", "data/diary", "папка дневника — долгой памяти"),
                s.path("working_memory_file", "data/working_memory.md", "файл средней памяти"),
                new Vision(
                        s.flag("vision_enabled", true, "видит ли она картинки и видео"),
                        s.get("vision_model", "",
                                "модель зрения для важного; ПУСТО — главная модель (llm_model) видит картинки "
                                        + "сама, напрямую (нативное зрение, если она мультимодальная)"),
                        s.get("vision_model_cheap", "",
                                "дешёвая модель зрения: стикеры, аватарки; пусто — тоже главная модель"),
                        s.get("vision_base_url", "",
                                "отдельный провайдер зрения; пусто — тот же, что у главной модели"),
                        s.get("vision_api_key", "",
                                "ключ провайдера зрения; пусто — ключ главной модели"),
                        s.path("vision_cache_dir", "cache/images", "кэш описаний картинок")),
                new Voice(
                        s.flag("voice_enabled", true, "может ли записывать голосовые"),
                        s.get("voice_provider", "openai", "чем синтезируется речь: openai или fish"),
                        s.get("voice_format", "pcm",
                                "в каком формате просим звук: pcm, wav, mp3 или opus; "
                                        + "что бы ни пришло, разбирается"),
                        s.getInherited("voice_base_url", llmBaseUrl,
                                "адрес синтеза речи; для fish — https://api.fish.audio/v1"),
                        s.getInherited("voice_api_key", llmPrimaryKey,
                                "ключ синтеза речи; для fish — ключ из fish.audio"),
                        s.get("voice_model", "google/gemini-3.1-flash-tts-preview",
                                "модель синтеза речи; для fish — s2.1-pro-free"),
                        s.get("voice_name", "Leda",
                                "голос: для openai — имя, для fish — reference_id голоса"),
                        s.get("voice_language", "ru",
                                "язык речи: без него синтез угадывает его по тексту; для fish не нужен"),
                        s.fraction("voice_speed", 1.2,
                                "скорость речи; для fish не нужен", 0.1, 10),
                        s.integer("voice_sample_rate", 24000,
                                "частота дискретизации синтеза: 8000, 12000, 16000, 24000 или 48000", 8000, 192000),
                        s.integer("voice_bitrate", 24000, "битрейт голосового сообщения", 4000, 512000),
                        s.path("voice_dir", "data/voice_messages", "куда складывать записанные голосовые")),
                new Hearing(
                        s.flag("hearing_enabled", true, "расшифровывать ли звук из присланных видео"),
                        s.getInherited("hearing_base_url", llmBaseUrl,
                                "адрес распознавания речи"),
                        s.getInherited("hearing_api_key", llmPrimaryKey,
                                "ключ распознавания речи"),
                        s.get("hearing_model", "openai/whisper-1", "модель распознавания речи"),
                        s.get("hearing_language", "ru", "язык, на котором говорят в видео")),
                new Camera(
                        s.flag("camera_enabled", true, "может ли делать снимки"),
                        s.get("camera_base_url", "https://aihorde.net/api/v2/", "адрес очереди рисования"),
                        s.get("camera_api_key", "", "ключ очереди рисования"),
                        java.util.Arrays.stream(s.get("camera_models",
                                "WAI-NSFW-illustrious-SDXL,AMPonyXL,AlbedoBase XL (SDXL),Nova Anime XL",
                                 "модель рисования; для постоянства стиля используется первая из списка").split(","))
                                .map(String::strip)
                                .filter(model -> !model.isEmpty())
                                .toList(),
                        s.path("camera_gallery", "data/gallery", "галерея снимков"),
                         s.get("camera_reference_image", "",
                                 "PNG/JPEG-референс для автопортретов; требует поддержки images/edits у шлюза")),
                new Llm(
                        llmBaseUrl,
                        s.require("llm_model", "название модели"),
                        llmApiKey,
                        s.fraction("llm_temperature", 0.2, "температура модели; 0 — детерминированно, выше — разнообразнее", 0, 2)),
                new Embedding(
                        s.getInherited("embedding_base_url", llmBaseUrl,
                                "адрес эмбеддингов; пусто — адрес модели; "
                                        + "для локальной модели: http://127.0.0.1:11434/v1"),
                        s.get("embedding_api_key", "",
                                "ключ эмбеддингов; пусто — без ключа (у локального сервера он не нужен); "
                                        + "заданный явно ключ не подменяется ключом модели"),
                        s.get("embedding_model", "openai/text-embedding-3-large",
                                "модель для векторов памяти")),
                new Character(
                        s.get("character_name", "Yukiko", "имя"),
                        s.getAllowingBlank("character_surname", "Shirakawa",
                                "фамилия (необязательно; пусто — без фамилии)"),
                        s.get("character_nickname", "@your_username", "ник в Telegram"),
                        s.getAllowingBlank("character_birthday", "2007-03-14",
                                "день рождения в формате ГГГГ-ММ-ДД; пусто — не упоминается")),
                new Around(
                        s.fraction("around_latitude", 55.75, "широта места, где она «живёт» (погода)", -90, 90),
                        s.fraction("around_longitude", 37.62, "долгота места, где она «живёт» (погода)", -180, 180)),
                new Browser(
                        s.flag("browser_enabled", false,
                                "дать ли ей браузер (Camoufox), чтобы сидеть на сайтах и в соцсетях"),
                        s.path("browser_profile_dir", "data/browser/profile",
                                "постоянный профиль браузера: в нём остаются входы на сайты"),
                        s.get("browser_locale", "ru-RU", "язык/регион браузера"),
                        s.get("browser_timezone", "Europe/Moscow", "часовой пояс браузера"),
                        s.get("browser_user_agent", "",
                                "строка браузера; пусто — оставить свою"),
                        s.integer("browser_xvfb_display", 99,
                                "номер дисплея Xvfb для headed-режима на Linux без физического дисплея; "
                                        + "0 = не использовать Xvfb, >0 = номер виртуального дисплея (например 99)", 0, 1000),
                         s.get("browser_firefox_library_dir", "",
                                 "каталог совместимых библиотек FFmpeg для рабочего Firefox под Linux")));
        if (sync) s.sync();
        return config;
    }
}
