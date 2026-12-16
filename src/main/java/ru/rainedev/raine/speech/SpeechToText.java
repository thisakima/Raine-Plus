package ru.rainedev.raine.speech;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmFailure;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;

/**
 * Распознавание речи из файла.
 * <p>
 * Голосовые и кружки расшифровывает сам Telegram — за премиум, качественно
 * и бесплатно для нас. Но у обычного видео он этого не делает, а половина
 * смысла ролика обычно как раз в звуке. Для таких случаев есть этот путь.
 */
public final class SpeechToText {

    private static final Logger log = LoggerFactory.getLogger(SpeechToText.class);

    /** Тело ответа распознавания больше этого — не ответ, а мусор шлюза. */
    private static final long MAX_RESPONSE_BYTES = 16L * 1024 * 1024;

    private static final String BOUNDARY = "----RaineAudioBoundary";

    /**
     * Что просим у модели, которая умеет слушать.
     * <p>
     * Раньше здесь стояло «Be concise» — и модель отвечала одной строкой
     * «женский голос говорит спокойно», выбрасывая всё, что делает звук
     * понятным: кто говорит и сколько их, какие слова, какая эмоция, что на
     * фоне, что менялось по ходу. Для разговора этого мало: по такой записи
     * нельзя понять, шутят там или ссорятся, и один человек говорит или двое.
     * <p>
     * Теперь просим полную картину, но с жёсткой границей: только слышимое.
     * Домысел («наверное, она улыбается») — не описание, а выдумка, и в память
     * он попадать не должен.
     */
    private static final String AUDIO_DESCRIPTION_PROMPT = """
            Listen to this audio and describe everything you can actually hear, in Russian, \
            as a detailed report for someone who cannot play the clip. Be thorough, not padded: \
            every sentence must carry something heard.

            Speech — first and in most detail:
            - the words themselves, quoted as heard; if a word is unclear, mark it (неразборчиво) instead of guessing;
            - who is speaking: how many voices, and for each — gender, approximate age, timbre (high/low, soft/harsh), \
            whether it sounds close to the mic or far away;
            - the language and dialect, if it is not obvious;
            - how it is said: emotion (calm, warm, irritated, tired, joking, tense, excited, sad), pace (slow, hurried), \
            volume, whether the voice is steady or shaking, laughter, sighing, hesitation, filler words;
            - where the emphasis falls and how the intonation moves — flat, rising at the end, sharp.

            Everything around the speech:
            - music: whether it is there at all, genre, which instruments you can pick out, tempo, vocals or not;
            - noises: traffic, wind, room hum, keyboard, dishes, footsteps, door, pets, other people talking in the distance;
            - the space itself, as far as it is audible: a small room, a street, a big hall, an echo, a phone-call quality.

            How it changes over time: what happens at the start, in the middle, at the end — did someone start \
            talking, did the music stop, did the volume change. Note the timestamps roughly, like "ближе к середине".

            Rules:
            - Describe only what you actually hear. Never invent words, names, identities, lyrics or events.
            - Separate what you hear from what you guess: "похоже на" is allowed, stated as a guess.
            - If a song or artist is recognizable, name it and add that you may be wrong; if not, say it is unclear.
            - If the clip is silent, or there is only noise, or nothing intelligible — say exactly that and stop.
            - No preamble, no self-reference, no "as an AI". Just the description.
            """;

    private final ObjectMapper mapper = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

    private final Config.Hearing config;

    /**
     * Модель, которая уже сработала. Без этого каждая расшифровка сначала
     * бьётся в настроенную чат-модель, получает «model unavailable» и только
     * потом доходит до рабочей — лишний запрос и лишняя задержка.
     */
    private volatile String workingModel;
    private volatile long blockedUntil;

    private boolean unavailable() {
        return Thread.currentThread().isInterrupted() || System.currentTimeMillis() < blockedUntil;
    }

    private boolean failed(LlmFailure failure) {
        if (failure == null) return false;
        // Все модели слуха используют один ключ. Его отказ нельзя исправить сменой модели.
        if (failure.requiresOperator()) {
            blockedUntil = System.currentTimeMillis() + Duration.ofMinutes(5).toMillis();
            log.warn("Распознавание приостановлено на 5 минут, проверьте ключ и баланс ({}).", failure.status());
        }
        return true;
    }

    /**
     * Аудио-чат модель, которой шлюз отказал навсегда (например «нет доступного
     * канала … unsupported_input_modality»). Без кэша отказа КАЖДОЕ видео сначала
     * платит один заведомо обречённый запрос chat/completions (90 с таймаут) —
     * именно так рождался WARN на каждом ролике, хотя дальше всё работало через
     * whisper. Сброс — только явной сменой модели в конфиге: здесь модель та же.
     */
    private volatile String audioChatRefusedModel;

    public SpeechToText(Config.Hearing config) {
        this.config = config;
    }

    public boolean isAvailable() {
        return config.enabled() && config.apiKey() != null && !config.apiKey().isBlank();
    }

    /**
     * Модели распознавания по очереди. В конфиге часто стоит чат-модель
     * (например google/gemini-3.8-flash), а она на /audio/transcriptions
     * отвечает «model unavailable». Поэтому после настроенной модели пробуем
     * рабочие транскрипционные модели шлюза, затем стандартный whisper-1.
     * Порядок важен: на plusvibe whisper-1 есть в каталоге, но
     * /audio/transcriptions его не обслуживает — первый запасной должен быть
     * тем, который реально отвечает.
     */
    java.util.List<String> models() {
        java.util.List<String> list = new java.util.ArrayList<>();
        if (workingModel != null) {
            list.add(workingModel);
        }
        if (config.model() != null && !config.model().isBlank()
                && !config.model().strip().equals(workingModel)) {
            list.add(config.model().strip());
        }
        for (String fallback : new String[]{
                "whisper-large-v3-turbo", "gpt-4o-mini-transcribe", "whisper-1", "openai/whisper-1"}) {
            if (!list.contains(fallback)) {
                list.add(fallback);
            }
        }
        return list;
    }

    /** Аудиофайл больше этого не слушаем: дорожка из часового фильма в память не нужна. */
    private static final long MAX_AUDIO_BYTES = 50L * 1024 * 1024;

    /** @return что услышано или пусто, если не вышло */
    public Optional<String> listen(Path audio) {
        try {
            if (Files.size(audio) > MAX_AUDIO_BYTES) {
                log.info("Аудио {} великовато — слушать не буду", audio.getFileName());
                return Optional.empty();
            }
            String name = audio.getFileName().toString();
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            String type = lower.endsWith(".webm") ? "audio/webm"
                    : lower.endsWith(".wav") ? "audio/wav"
                    : lower.endsWith(".mp3") || lower.endsWith(".mpeg") ? "audio/mpeg"
                    : lower.endsWith(".ogg") || lower.endsWith(".oga") || lower.endsWith(".opus") ? "audio/ogg"
                    // mp4/m4a/aac/flac — не «ogg по умолчанию»: неверный
                    // Content-Type гарантировал отказ, и такой файл молча
                    // тратил 90-секундный таймаут на каждом ролике
                    : lower.endsWith(".mp4") || lower.endsWith(".m4a") ? "audio/mp4"
                    : lower.endsWith(".aac") ? "audio/aac"
                    : lower.endsWith(".flac") ? "audio/flac"
                    : lower.endsWith(".weba") ? "audio/webm"
                    : "application/octet-stream";
            return listen(Files.readAllBytes(audio), name, type);
        } catch (IOException e) {
            log.warn("Не удалось прочитать аудио: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Распознать фрагмент непосредственно из памяти, без скачивания ролика. */
    public Optional<String> listen(byte[] audio, String filename, String contentType) {
        return listenDetailed(audio, filename, contentType).map(Result::text);
    }

    public record Result(String text, String model, boolean audioUnderstanding) {}

    public Optional<Result> listenDetailed(byte[] audio, String filename, String contentType) {
        if (!isAvailable() || unavailable()) {
            return Optional.empty();
        }
        if (audio == null || audio.length == 0 || audio.length > MAX_AUDIO_BYTES) return Optional.empty();
        contentType = audioType(contentType);
        // Тишина — не повод спрашивать модель. Проверено на этом шлюзе:
        // gemini-3.8-flash на двух секундах нулей «слышит» «Yeah, yeah» или
        // «Thank you», а whisper на чистом тоне выдаёт «Субтитры сделал
        // DimaTorzok». Любая модель на пустом звуке что-нибудь придумает —
        // и это уйдёт в память как услышанное. Поэтому тишину отсекаем сами.
        if (isSilent(audio, contentType)) {
            log.debug("Звук тихий — слушать нечего, модель не спрашиваю");
            return Optional.empty();
        }
        if (isAudioChatModel(config.model())
                && !config.model().strip().equals(audioChatRefusedModel)) {
            Optional<String> heard = listenWithAudioChat(audio, contentType);
            if (heard.isPresent() && !isInventedTranscript(heard.get())) {
                return Optional.of(new Result(heard.get(), config.model(), true));
            }
            // мультимодальная модель не съела формат (неизвестный mime и т.п.) —
            // пробуем транскрипционные, как для обычной конфигурации
        }
        for (String model : models()) {
            if (unavailable()) return Optional.empty();
            if (isAudioChatModel(model)) continue;
            Optional<String> heard = listenWith(audio, filename, contentType, model);
            // Успешная пустая расшифровка означает отсутствие речи.
            if (heard.isPresent() && heard.get().isEmpty()) return Optional.empty();
            if (heard.isPresent() && !isInventedTranscript(heard.get())) {
                workingModel = model;
                return Optional.of(new Result(heard.get(), model, false));
            }
        }
        return Optional.empty();
    }

    static boolean isAudioChatModel(String model) {
        if (model == null) return false;
        String name = model.toLowerCase(java.util.Locale.ROOT);
        return name.contains("gemini") || (name.contains("qwen") && name.contains("omni"));
    }

    /**
     * Отказ шлюза по модальности аудио как класс, а не один текст: у разных
     * шлюзов формулировки разные, маркеры стабильны — код ошибки, поле
     * modality и фраза про канал. Случайный 400 про размер/формат сюда не
     * должен попадать, иначе мы навсегда отключим рабочей модели слух.
     */
    static boolean isAudioModalityRefusal(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) return false;
        String body = responseBody.toLowerCase(java.util.Locale.ROOT);
        return body.contains("unsupported_input_modality")
                || body.contains("\"modality\":\"audio\"")
                || body.contains("\"modality\": \"audio\"")
                || body.contains("no_lane")
                || body.contains("нет доступного канала")
                || body.contains("не читает аудио");
    }

    /**
     * Есть ли в звуке вообще что-то, кроме тишины.
     * <p>
     * WAV считается по 16-битным отсчётам напрямую; OGG/Opus и MP3 сначала
     * декодируются в PCM. Считать ненулевые байты сжатого контейнера нельзя:
     * у тишины в Ogg всё равно ненулевые заголовки страниц и пакеты Opus,
     * поэтому гард от галлюцинаций отключался на реальных голосовых.
     * Порог низкий намеренно: тихая речь у микрофона не должна считаться
     * тишиной, а вот цифровые нули — должны.
     */
    static boolean isSilent(byte[] audio, String contentType) {
        if (audio == null || audio.length == 0) {
            return true;
        }
        String type = contentType == null ? "" : contentType.toLowerCase(java.util.Locale.ROOT);
        if (type.contains("wav") || (audio.length > 12 && audio[0] == 'R' && audio[1] == 'I'
                && audio[8] == 'W' && audio[9] == 'A')) {
            // ищем data-чанк, считаем RMS по 16-битным отсчётам
            int at = 12;
            while (at + 8 <= audio.length) {
                String name = new String(audio, at, 4, java.nio.charset.StandardCharsets.US_ASCII);
                int size = (audio[at + 4] & 0xFF) | ((audio[at + 5] & 0xFF) << 8)
                        | ((audio[at + 6] & 0xFF) << 16) | ((audio[at + 7] & 0xFF) << 24);
                if (name.equals("data")) {
                    int from = at + 8;
                    // долгая арифметика: битый size около Integer.MAX_VALUE
                    // переполнял int-сумму в отрицательную, и проверка ниже
                    // пропускала чанк за пределы массива
                    int to = size > 0 && (long) from + size <= audio.length ? from + size : audio.length;
                    double sum = 0;
                    long count = 0;
                    for (int i = from; i + 1 < to; i += 2) {
                        short sample = (short) ((audio[i] & 0xFF) | (audio[i + 1] << 8));
                        sum += (double) sample * sample;
                        count++;
                    }
                    if (count == 0) return true;
                    return Math.sqrt(sum / count) < 12;   // около -68 dBFS
                }
                if (size < 0 || (long) at + 8 + size > audio.length) break;
                at += 8 + size + (size & 1);
            }
        }
        // OGG/Opus и MP3: байтовый счётчик бесполезен — у тишины в контейнере
        // всё равно ненулевые заголовки. Декодируем в PCM и считаем RMS.
        if (type.contains("ogg") || type.contains("opus")
                || type.contains("mpeg") || type.contains("mp3")) {
            try {
                return pcmSilent(Sound.decode(audio, contentType, 16000));
            } catch (RuntimeException undecodable) {
                // битый контейнер или формат без декодера — ниже байтовая эвристика
            }
        }
        // не WAV и не декодированный сжатый звук: считаем долю ненулевых байтов.
        // Пустой контейнер — почти весь нули.
        int nonZero = 0;
        for (byte b : audio) {
            if (b != 0) nonZero++;
        }
        // Без целочисленного деления: для тела короче 50 байт audio.length/50
        // давало 0, и полностью нулевой звук проходил как «не тихий» — гард
        // от галлюцинаций отключался как раз на коротких обрезках.
        return (long) nonZero * 50 < audio.length;   // меньше 2% ненулевых
    }

    /** RMS по уже декодированным 16-битным отсчётам; та же шкала, что у WAV. */
    private static boolean pcmSilent(short[] samples) {
        if (samples == null || samples.length == 0) return true;
        double sum = 0;
        for (short sample : samples) {
            sum += (double) sample * sample;
        }
        return Math.sqrt(sum / samples.length) < 12;   // около -68 dBFS
    }

    /**
     * Известные «призраки» распознавания: фразы, которые модели выдают на
     * звуке без речи. Whisper на чистом тоне пишет «Субтитры сделал
     * DimaTorzok», на шуме — «Продолжение следует», на музыке — «Спасибо за
     * просмотр». Это не услышанное, а заученный хвост обучающих данных, и в
     * память он попадать не должен.
     */
    private static final String[] INVENTED = {
            "субтитры сделал", "субтитры создавал", "субтитры созданы", "субтитры подготовил",
            "продолжение следует", "спасибо за просмотр", "спасибо за внимание",
            "подписывайтесь на канал", "ставьте лайки", "не забудьте подписаться",
            "редактор субтитров", "корректор", "dimatorzok",
            "thanks for watching", "subscribe to my channel", "amara.org",
    };

    /**
     * Сколько слов должно остаться сверх «призрака», чтобы ответ считался
     * настоящей речью. Сам по себе призрак — 15–25 знаков; настоящая реплика
     * с такой концовкой заметно длиннее.
     */
    private static final int REAL_SPEECH_MIN_CHARS = 40;

    static boolean isInventedTranscript(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        String remainder = lower;
        String found = null;
        for (String ghost : INVENTED) {
            if (lower.contains(ghost)) {
                found = ghost;
                remainder = remainder.replace(ghost, " ");
            }
        }
        if (found == null) {
            return false;
        }
        // Выдумка — только если призрак и составляет весь ответ. В настоящей
        // речи ролика «спасибо за просмотр» и «подписывайтесь на канал» —
        // тоже произнесённые слова: раньше любая расшифровка с такой
        // концовкой отбрасывалась целиком (вместе с whisper-фолбэком), и
        // ролик оставался неуслышанным.
        long spoken = remainder.codePoints().filter(Character::isLetterOrDigit).count();
        if (spoken >= REAL_SPEECH_MIN_CHARS) {
            return false;
        }
        log.debug("Распознавание вернуло заученный хвост ({}), это не речь: {}", found, text);
        return true;
    }

    /** Multimodal models use chat completions; Qwen Omni accepts WAV or MP3. */
    private Optional<String> listenWithAudioChat(byte[] audio, String contentType) {
        String format = switch (contentType) {
            case "audio/wav" -> "wav";
            case "audio/mpeg" -> "mp3";
            case "audio/ogg" -> "ogg";
            case "audio/webm" -> "webm";
            default -> "";
        };
        if (format.isEmpty()) return Optional.empty();
        boolean qwen = config.model().toLowerCase(java.util.Locale.ROOT).contains("qwen");
        // OGG у нас всегда с кодеком Opus (так пишет OggOpus), а аудио-чат
        // модели принимают OGG Vorbis — другой кодек, и такой файл они
        // отвергают. Поэтому звук из видео переводим в WAV для ЛЮБОЙ
        // аудио-чат модели, а не только для Qwen: WAV понимают все, и он не
        // зависит от того, какой кодек оказался в контейнере.
        if (format.equals("ogg")) {
            try {
                audio = wav(Sound.ogg(audio, 16000), 16000);
                format = "wav";
            } catch (IOException | RuntimeException e) {
                log.warn("Не удалось подготовить Ogg для {}: {}", config.model(), e.getMessage());
                return Optional.empty();
            }
        }
        var body = mapper.createObjectNode();
        body.put("model", config.model());
        // Предел ответа: это не короткая реплика, а пересказ звука ролика,
        // который может длиться минуты. 512 токенов обрывали длинную речь
        // на середине — модель просто не успевала сказать, что было дальше.
        body.put("max_tokens", 2048);
        body.put("temperature", 0.2);
        if (qwen) body.put("reasoning_effort", "none");
        var parts = body.putArray("messages").addObject().put("role", "user").putArray("content");
        parts.addObject().put("type", "text").put("text", AUDIO_DESCRIPTION_PROMPT);
        var input = parts.addObject().put("type", "input_audio").putObject("input_audio");
        input.put("data", java.util.Base64.getEncoder().encodeToString(audio));
        input.put("format", format);
        try {
            String url = config.baseUrl().endsWith("/") ? config.baseUrl() : config.baseUrl() + "/";
            var request = HttpRequest.newBuilder(URI.create(url + "chat/completions"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + config.apiKey())
                    .timeout(Duration.ofSeconds(90))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build();
            var response = ru.rainedev.raine.storage.BoundedRead.sendText(
                    http, request, MAX_RESPONSE_BYTES, "Ответ аудио-чата");
            if (response.statusCode() / 100 != 2) {
                String bodyText = response.body() == null ? "" : response.body();
                failed(new LlmFailure(response.statusCode(), bodyText));
                if (unavailable()) return Optional.empty();
                // «нет канала, который читает аудио» — это не временный сбой, а
                // свойство пары (модель, шлюз) сейчас: повторять на каждом видео
                // бессмысленно. Запоминаем отказ и впредь идём сразу в whisper —
                // WARN остаётся один раз, а не на каждом ролике.
                if (isAudioModalityRefusal(bodyText)) {
                    audioChatRefusedModel = config.model().strip();
                    log.warn("Аудио в {} не уходит: шлюз сообщил, что канала с аудио нет "
                            + "(HTTP {}). Больше пробовать не буду — распознавание пойдёт "
                            + "через транскрипционную модель. Ответ: {}", config.model(),
                            response.statusCode(), bodyText);
                } else {
                    log.warn("Аудио в {}: HTTP {}: {}", config.model(), response.statusCode(), bodyText);
                }
                return Optional.empty();
            }
            String dropped = response.headers().firstValue("x-pv-dropped-params").orElse("");
            if (qwen && dropped.contains("reasoning_effort")) log.warn("Шлюз не применил reasoning_effort для {}", config.model());
            var root = mapper.readTree(response.body());
            if (failed(OpenAiCompatibleClient.embeddedFailure(root))) return Optional.empty();
            var reasoningTokens = root.path("usage").path("completion_tokens_details").path("reasoning_tokens");
            if (qwen && reasoningTokens.asInt(0) > 0) {
                log.warn("{} вернула {} reasoning-токенов при reasoning_effort=none", config.model(), reasoningTokens.asInt());
            }
            // Модель могла не принять аудио вовсе: шлюз отвечает 200, но звук
            // молча выбрасывает, а модель сочиняет правдоподобное описание.
            // Проверено на gemini-3.1-flash-lite: на чистой тишине отвечала
            // «слышно женский голос», на реальной речи не разобрала ни слова,
            // и usage показывал audio_tokens=0 при 191 текстовом токене.
            // Такой ответ — выдумка, и в память он попадать не должен: считаем
            // это отказом, чтобы сработал запасной путь (whisper).
            var choice = root.path("choices").path(0);
            var message = choice.path("message");
            var finish = choice.path("finish_reason");
            if ((choice.hasNonNull("finish_reason") && !finish.isTextual())
                    || ChatResponse.incompleteReason(finish.asText(""))
                    || (message.has("role") && !"assistant".equals(message.path("role").textValue()))
                    || !message.path("content").isTextual() || !message.path("refusal").asText("").isBlank()
                    || (message.hasNonNull("tool_calls") && !message.path("tool_calls").isEmpty())
                    || message.hasNonNull("function_call")) {
                log.warn("Неполный или некорректный ответ {} — перехожу на распознавание", config.model());
                return Optional.empty();
            }
            var audioTokens = root.path("usage").path("prompt_tokens_details").path("audio_tokens");
            if (audioTokens.isNumber() && audioTokens.asLong() == 0) {
                log.warn("Модель {} не получила аудио (audio_tokens=0) — ответ был бы выдумкой, "
                        + "перехожу на распознавание", config.model());
                return Optional.empty();
            }
            String text = message.get("content").textValue().strip();
            return text.isEmpty() ? Optional.empty() : Optional.of(text);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            log.warn("Не удалось передать аудио в {}: {}", config.model(), e.getMessage());
            return Optional.empty();
        }
    }

    private static byte[] wav(short[] samples, int sampleRate) {
        var out = java.nio.ByteBuffer.allocate(44 + samples.length * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + samples.length * 2);
        out.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1);
        out.putInt(sampleRate).putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16);
        out.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samples.length * 2);
        for (short sample : samples) out.putShort(sample);
        return out.array();
    }

    private Optional<String> listenWith(byte[] audio, String filename, String contentType, String model) {
        // Шлюз иногда отвечает 5xx на ровном месте («media_submit_failed»).
        // Это временное, поэтому один короткий повтор, а не смена модели.
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                byte[] body = multipart(audio, filename, contentType, model);
                String url = config.baseUrl().endsWith("/") ? config.baseUrl() : config.baseUrl() + "/";
                HttpRequest request = HttpRequest.newBuilder(URI.create(url + "audio/transcriptions"))
                        .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                        .header("Authorization", "Bearer " + config.apiKey())
                        .timeout(Duration.ofMinutes(3))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build();

                var response = ru.rainedev.raine.storage.BoundedRead.sendText(
                        http, request, MAX_RESPONSE_BYTES, "Ответ распознавания");
                int status = response.statusCode();
                if (status / 100 != 2) {
                    failed(new LlmFailure(status, response.body()));
                    if (unavailable()) return Optional.empty();
                    log.warn("Распознавание моделью {} вернуло HTTP {}", model, status);
                    // 408/429 — тоже временные: без повтора все модели подряд
                    // упирались в тот же rate limit и звук терялся.
                    if ((status == 408 || status == 429) && attempt < 2) {
                        Thread.sleep(retryMillis(response.headers().firstValue("Retry-After").orElse("")));
                        continue;
                    }
                    // 5xx — временная беда шлюза, повторяем; остальные 4xx —
                    // модель не подходит, сразу идём к следующей
                    if (status >= 500 && attempt < 2) {
                        Thread.sleep(500);
                        continue;
                    }
                    return Optional.empty();
                }
                com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(response.body());
                if (root == null || failed(OpenAiCompatibleClient.embeddedFailure(root))
                        || !root.path("text").isTextual()) return Optional.empty();
                return Optional.of(root.get("text").textValue().strip());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (ru.rainedev.raine.storage.BoundedRead.TooLargeException tooLarge) {
                // Тело больше лимита не станет меньше при повторе: второй раз
                // качать те же >16 МБ бессмысленно.
                log.warn("Ответ распознавания {} больше лимита: {}", model, tooLarge.getMessage());
                return Optional.empty();
            } catch (IOException e) {
                log.warn("Распознать речь моделью {} не вышло (попытка {}): {}", model, attempt, e.getMessage());
                if (attempt >= 2) {
                    return Optional.empty();
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    static long retryMillis(String header) {
        try {
            long seconds = Long.parseLong(header.strip());
            // Ограничиваем до умножения, иначе переполнение даёт отрицательный sleep.
            return seconds < 0 ? 1000 : Math.min(seconds, 5) * 1000;
        } catch (NumberFormatException ignored) {
            return 1000;
        }
    }

    /** Одна нормализация для аудиочата и multipart, включая параметры codecs. */
    static String audioType(String raw) {
        String type = raw == null ? "" : raw.split(";", 2)[0].strip().toLowerCase(java.util.Locale.ROOT);
        return switch (type) {
            case "audio/x-wav", "audio/wave" -> "audio/wav";
            case "audio/mp3" -> "audio/mpeg";
            case "audio/opus" -> "audio/ogg";
            case "audio/webm", "audio/wav", "audio/mpeg", "audio/ogg",
                    "audio/mp4", "audio/aac", "audio/flac" -> type;
            default -> "application/octet-stream";
        };
    }

    /** Файл отправляется формой — так этот метод и устроен у всех, кто его умеет. */
    private byte[] multipart(byte[] audio, String filename, String contentType, String model) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(field("model", model));
        out.write(("--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename.replaceAll("[^A-Za-z0-9._-]", "_") + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(audio);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        if (!config.language().isBlank()) {
            out.write(field("language", config.language()));
        }
        out.write(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static byte[] field(String name, String value) {
        return ("--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n").getBytes(StandardCharsets.UTF_8);
    }
}
