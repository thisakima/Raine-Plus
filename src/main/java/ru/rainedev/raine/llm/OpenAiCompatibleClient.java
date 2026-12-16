package ru.rainedev.raine.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;

/**
 * Клиент к любому OpenAI-совместимому эндпоинту (routerai, openrouter, ollama).
 * <p>
 * Стриминг сознательно не используется: в агентном цикле важен цельный ответ
 * с вызовами инструментов, а не постепенный вывод текста.
 */
public final class OpenAiCompatibleClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleClient.class);
    private static final int MAX_ATTEMPTS = 3;

    /** С этого размера запрос считается тяжёлым и шлюз начинает отваливаться. */
    private static final int LARGE_REQUEST_KB = 180;

    /**
     * Предел длины ответа. Без него модель изредка застревает в бесконечном
     * рассуждении, и ход упирается в предел времени вместо ответа.
     */
    private static final int MAX_OUTPUT_TOKENS = 8192;

    /**
     * Признак разговора. Посредник держит по нему кэш подсказки: при двух
     * десятках шагов на одно уведомление разница видна прямо в счёте.
     */
    private final String sessionId = java.util.UUID.randomUUID().toString();

    private final ObjectMapper mapper = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature())
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    @FunctionalInterface
    interface Sender {
        HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException;
    }

    private final Sender sender;
    private final java.util.function.Consumer<Duration> pause;

    private final Config.Llm config;
    /**
     * Ключи основной модели по порядку: первый — основной. Несколько ключей
     * задаются через запятую в llm_api_key; отказ по балансу относится к
     * ключу, а не к модели, и такой ключ просто выбывает из перебора.
     */
    private final List<String> keys;
    /** Последний сработавший ключ для журнала переключений. */
    private volatile int activeKey;
    /** Ключи эмбеддингов: пустой ключ — «без авторизации» (локальный сервер). */
    private final List<String> embeddingKeys;
    /**
     * Живая температура (горячая правка конфига). Температура — часть
     * голоса, а не запуска: раньше клиент создавался один раз при старте
     * со снимком Config.Llm, и правка llm_temperature в файле молча не
     * применялась до рестарта (в трафике неделями ехала старая 0.7 при
     * записанной 1.0). Модель/адрес/ключ остаются start-only: их смена —
     * перезапуск, как и раньше.
     */
    private volatile double liveTemperature = Double.NaN;

    /** Применить новую температуру из горячего конфига; неконечная игнорируется. */
    public void setLiveTemperature(double temperature) {
        if (Double.isFinite(temperature)) {
            liveTemperature = Math.clamp(temperature, 0.0, 2.0);
        }
    }
    /**
     * Блокировка отказа оператором: раздельно по аккаунту. Отказ по оплате
     * относится к аккаунту, а не к пути, поэтому ключ — адрес и ключ.
     * Действует {@link #BLOCKED_TTL}, не навсегда: транзиентный 403 от шлюза
     * не должен хоронить все вызовы до рестарта.
     */
    private record Block(LlmFailure failure, long until) {}

    /** Ключ — адрес и ключ: отказ по оплате относится к аккаунту, а не к пути.
     *  Один шлюз с одним ключом глушится целиком (как и раньше), но
     *  отдельный провайдер зрения или эмбеддингов живёт своей жизнью. */
    private final java.util.Map<String, Block> blocked = new java.util.concurrent.ConcurrentHashMap<>();
    /** Предел модели эмбеддингов — 8192 токена; на кириллице это заметно меньше букв. */
    private static final int MAX_EMBEDDING_CHARS = 8_000;

    private static final java.time.Duration BLOCKED_TTL = java.time.Duration.ofMinutes(5);

    private final Config.Embedding embedding;

    public OpenAiCompatibleClient(Config.Llm config, Config.Embedding embedding) {
        this(config, embedding, defaultSender(), OpenAiCompatibleClient::sleep);
    }

    OpenAiCompatibleClient(Config.Llm config, Config.Embedding embedding, Sender sender,
                           java.util.function.Consumer<Duration> pause) {
        this.config = config;
        this.embedding = embedding;
        this.keys = List.copyOf(config.apiKeys());
        this.embeddingKeys = List.copyOf(embedding.apiKeys());
        this.sender = sender;
        this.pause = pause;
    }

    /** Тело ответа больше этого — не ответ модели, а поломка/атака шлюза:
     *  chat completion с инструментами и эмбеддинг укладываются с запасом,
     *  а без предела BodyHandlers.ofString читал тело целиком в память. */
    static final long MAX_RESPONSE_BYTES = 32L * 1024 * 1024;

    private static Sender defaultSender() {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        return request -> ru.rainedev.raine.storage.BoundedRead.sendText(
                http, request, MAX_RESPONSE_BYTES, "Ответ эндпоинта");
    }

    @Override
    public String modelName() {
        return config.model();
    }

    @Override
    public ChatResponse chat(String systemPrompt, List<Message> history, JsonNode tools) {
        ChatResponse response = complete(chatBody(systemPrompt, history, tools), Duration.ofMinutes(5), MAX_ATTEMPTS);
        // посредники перед DeepSeek иногда не распарс tool-call и отдают его
        // сырыми DSML-тегами в тексте. Вне tools-режима это видно по мусору в
        // text(): один ретрай собирает чистый ответ.
        // Решаем по фактическому наличию инструментов в теле: пустой массив
        // tools тоже уходит без инструментов, а нормальный ответ, цитирующий
        // XML/HTML, не должен приниматься за сырой tool-call (это была бы
        // двойная оплата и потеря содержания)
        boolean toolsWired = tools != null && tools.isArray() && !tools.isEmpty();
        if (!toolsWired && isRawToolMarkup(response.text())) {
            log.warn("Ответ модели пришёл сырыми tool-тегами — запрашиваю заново");
            ChatResponse discarded = response;
            response = complete(chatBody(systemPrompt, history, tools), Duration.ofMinutes(5), 2);
            // Токены выброшенного ответа тоже потрачены: без их учёта бюджеты
            // хода и сна видели только вторую половину счёта.
            response = withCombinedUsage(discarded, response);
        }
        return response;
    }

    /** Складывает usage двух запросов: первый ответ был оплачен, хоть и выброшен. */
    private static ChatResponse withCombinedUsage(ChatResponse first, ChatResponse second) {
        if (first == null || first.usage() == null) {
            return second;
        }
        if (second.usage() == null) {
            return new ChatResponse(second.id(), second.model(), second.choices(), first.usage());
        }
        ChatResponse.Usage a = first.usage();
        ChatResponse.Usage b = second.usage();
        ChatResponse.Usage sum = new ChatResponse.Usage(
                a.promptTokens() + b.promptTokens(),
                a.completionTokens() + b.completionTokens(),
                a.totalTokens() + b.totalTokens(),
                b.promptDetails(), b.cachedTokens(), b.promptCacheHitTokens(), b.cacheReadInputTokens(),
                b.cacheWriteTokens());
        return new ChatResponse(second.id(), second.model(), second.choices(), sum);
    }

    /** Сырой формат tool-call (DSML/gofer/шаблонный) в тексте вместо обычного ответа. */
    static boolean isRawToolMarkup(String text) {
        return text != null && (text.contains("<｜") || text.contains("DSML")
                || text.contains("<tool_call>") || text.contains("</tool_call>")
                || text.contains("<invoke") || text.contains("</invoke>"));
    }

    private ChatResponse complete(ObjectNode body, Duration timeout, int attempts) {
        String response = withKeys(config.baseUrl(), keys, true, "chat/completions", body, timeout, attempts);
        Transcript.save(withoutImageData(body), response);
        try {
            JsonNode root = mapper.readTree(response);
            validateToolBatch(root);
            ChatResponse parsed = mapper.treeToValue(root, ChatResponse.class);
            // literal null в теле (Jackson возвращает null) — тоже не ответ
            if (parsed == null) {
                throw new LlmFailure(502, "Шлюз вернул null вместо chat completion");
            }
            // Шлюз иногда отвечает 200 с {"error": ...} вместо chat completion:
            // без проверки это молча превратится в пустой ответ и повтор без пользы
            if (parsed.choices() == null || parsed.choices().isEmpty()) {
                // ответ шлюза — чужой текст: head не режет эмодзи пополам,
                // иначе в сообщении для модели остался бы непарный суррогат
                throw new LlmFailure(502, "Шлюз вернул 200 без choices: "
                        + ru.rainedev.raine.phone.ControlMarkers.head(response, 200) + "…");
            }
            var firstChoice = parsed.choices().getFirst();
            if (firstChoice == null || firstChoice.message() == null) {
                // choice без message — такой же пустой ответ; иначе next step
                // получит NoSuchElementException вместо понятной ошибки
                throw new LlmFailure(502, "Шлюз вернул choice без message");
            }
            if (parsed.usage() != null) {
                log.debug("LLM prefix cache: {} cached / {} input tokens",
                        parsed.usage().cachedInputTokens().map(String::valueOf).orElse("not reported"),
                        parsed.usage().promptTokens());
            }
            return parsed;
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось разобрать ответ модели", e);
        }
    }

    // Проверяем до преобразования в Message: там null-элементы отбрасываются.
    // Частичный пакет и одинаковые id нельзя ни выполнить, ни связать с результатами.
    private static void validateToolBatch(JsonNode root) {
        if (root == null) return;
        JsonNode choice = root.path("choices").path(0);
        JsonNode message = choice.path("message");
        if (message instanceof ObjectNode object) {
            // Ряд шлюзов опускает роль. Она понадобится при повторной отправке
            // истории и сохранении разговора. Явно чужая роль недопустима.
            if (!object.hasNonNull("role")) object.put("role", "assistant");
            if (!object.path("refusal").asText("").isBlank()) {
                // Частичный текст и команды при явном отказе не пригодны даже для памяти.
                ((ObjectNode) choice).put("finish_reason", "content_filter");
            }
            if (!"assistant".equals(object.path("role").textValue())) {
                throw new LlmFailure(502, "Шлюз вернул ответ с неверной ролью");
            }
        }
        if (choice.hasNonNull("finish_reason") && !choice.get("finish_reason").isTextual()) {
            throw new LlmFailure(502, "Шлюз вернул некорректную причину завершения ответа");
        }
        // При обрыве даже имя последнего инструмента может отсутствовать.
        // Сохраняем finish_reason и usage для следующего шага, команды отбрасываем целиком.
        if (ChatResponse.incompleteReason(choice.path("finish_reason").textValue())) {
            if (message instanceof ObjectNode object) object.remove("tool_calls");
            return;
        }
        JsonNode calls = message.path("tool_calls");
        if (calls.isMissingNode() || calls.isNull()) return;
        if (!calls.isArray()) throw new LlmFailure(502, "Шлюз вернул некорректный список инструментов");
        var ids = new java.util.HashSet<String>();
        for (JsonNode call : calls) {
            String id = call.path("id").textValue();
            String name = call.path("function").path("name").textValue();
            if (id == null || id.isBlank() || !ids.add(id) || name == null || name.isBlank()
                    || (call.has("type") && !"function".equals(call.path("type").textValue()))) {
                throw new LlmFailure(502, "Шлюз вернул неполные или неоднозначные вызовы инструментов");
            }
            if (!call.has("type")) ((ObjectNode) call).put("type", "function");
        }
    }

    ObjectNode chatBody(String systemPrompt, List<Message> history, JsonNode tools) {
        boolean withTools = tools != null && tools.isArray() && !tools.isEmpty();
        ObjectNode body = mapper.createObjectNode();
        body.put("model", config.model());
        // Тот же session_id, что и в заголовке x-session-id: часть шлюзов
        // кэш префикса держит по полю тела, а не по заголовку. Содержание
        // запроса не меняется — тот же идентификатор, уже отправляемый.
        body.put("session_id", sessionId);
        // NaN/Infinity Jackson сериализует строкой — провайдер ответит 400,
        // и все вызовы модели падут, пока конфиг не поправят руками
        double temperature = Double.isFinite(liveTemperature) ? liveTemperature : config.temperature();
        body.put("temperature", Double.isFinite(temperature) ? Math.clamp(temperature, 0.0, 2.0) : 0.7);
        body.put("max_tokens", MAX_OUTPUT_TOKENS);
        body.set("messages", wireMessages(buildMessages(systemPrompt, history, withTools)));
        if (withTools) {
            body.set("tools", tools);
            body.put("tool_choice", "auto");
        }
        return body;
    }

    /**
     * Сообщения так, как их ждёт эндпоинт. Текст реплик уходит как есть, а
     * приложенные картинки (скриншоты экрана) — отдельным сообщением
     * пользователя сразу после результатов инструментов того же шага:
     * картинку внутри tool-сообщения понимают не все посредники, а
     * пользовательскую — любой, и порядок «вызовы → результаты → снимки»
     * остаётся допустимым для всех.
     */
    private ArrayNode wireMessages(List<Message> messages) {
        ArrayNode out = mapper.createArrayNode();
        List<Attachment> shots = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            out.add(textMessage(message));
            if (!message.attachmentsOrEmpty().isEmpty()) {
                String what = firstLine(message.content());
                for (Message.Attachment shot : message.attachmentsOrEmpty()) {
                    shots.add(new Attachment(shot, "After " + (message.toolCallId() == null ? "your action" : message.toolCallId())
                            + " (" + what + "). " + (shot.caption() == null ? "" : shot.caption())));
                }
            }
            // снимки ждут, пока не кончатся результаты инструментов этого шага:
            // между tool-сообщениями пользовательское некоторые шлюзы не принимают
            boolean toolRunContinues = i + 1 < messages.size() && messages.get(i + 1).role() == Message.Role.TOOL;
            if (!shots.isEmpty() && !toolRunContinues) {
                out.add(imageMessage(shots));
                shots.clear();
            }
        }
        return out;
    }

    /** Снимок вместе с подписью: какая это картинка и в каких координатах по ней попадать. */
    private record Attachment(Message.Attachment image, String caption) {}

    /** Реплика только текстом — ровно тот JSON, что получался и раньше. */
    private ObjectNode textMessage(Message message) {
        ObjectNode node = mapper.createObjectNode();
        node.put("role", message.role().name().toLowerCase(java.util.Locale.ROOT));
        if (message.content() != null) {
            node.put("content", message.content());
        }
        if (message.toolCalls() != null) {
            node.set("tool_calls", mapper.valueToTree(message.toolCalls()));
        }
        if (message.toolCallId() != null) {
            node.put("tool_call_id", message.toolCallId());
        }
        if (message.reasoningContent() != null) {
            node.put("reasoning_content", message.reasoningContent());
        }
        return node;
    }

    private ObjectNode imageMessage(List<Attachment> shots) {
        ObjectNode node = mapper.createObjectNode();
        node.put("role", "user");
        var parts = node.putArray("content");
        parts.addObject().put("type", "text").put("text", "Images attached to your recent actions, oldest first. Each "
                + "picture is preceded by what it shows; a browser screenshot also says how its coordinates are counted. "
                + "Take click coordinates only from a whole-screen screenshot, in the scale its caption names: x to the "
                + "right, y downwards.");
        for (Attachment shot : shots) {
            parts.addObject().put("type", "text").put("text", shot.caption());
            addImage(parts, shot.image());
        }
        return node;
    }

    private static void addImage(ArrayNode parts, Message.Attachment image) {
        parts.addObject()
                .put("type", "image_url")
                .putObject("image_url")
                .put("url", "data:" + image.mime() + ";base64,"
                        + java.util.Base64.getEncoder().encodeToString(image.data()));
    }

    private static String firstLine(String content) {
        if (content == null || content.isBlank()) {
            return "done";
        }
        String line = content.strip().lines().findFirst().orElse("done");
        // подпись идёт в ТЕЛО запроса: полусуррогат на границе шлюз
        // отвергает с 400, и момент падает
        return ru.rainedev.raine.phone.ControlMarkers.cut(line, 160);
    }

    /** Копия запроса без самих картинок: журнал читают глазами, а не base64. */
    static JsonNode withoutImageData(JsonNode body) {
        JsonNode copy = body.deepCopy();
        for (JsonNode message : copy.path("messages")) {
            JsonNode content = message.path("content");
            if (!content.isArray()) continue;
            for (JsonNode part : content) {
                JsonNode imageUrl = part.path("image_url");
                JsonNode url = imageUrl.path("url");
                if (url.isTextual() && url.textValue().startsWith("data:")) {
                    ((ObjectNode) imageUrl).put("url", "[image omitted, " + url.textValue().length() + " chars]");
                }
            }
        }
        return copy;
    }

    /**
     * Ставит неизменную системную инструкцию перед динамической историей.
     * Если старый вызывающий передал тот же префикс в истории, не дублирует его.
     * <p>
     * Вспомогательные вызовы (память, дневник, пересказ) идут без инструментов,
     * но в контексте живого разговора остаются assistant tool_calls и
     * tool-результаты. Без описания инструментов шлюз отвечает 400, поэтому
     * такой разговор разворачивается в обычный текст.
     */
    static List<Message> buildMessages(String systemPrompt, List<Message> history, boolean withTools) {
        List<Message> prepared = withTools ? history : flatten(history);
        List<Message> messages = new ArrayList<>(prepared.size() + 1);
        int first = 0;
        String prefix = systemPrompt;
        if ((prefix == null || prefix.isBlank()) && !prepared.isEmpty()
                && prepared.getFirst().role() == Message.Role.SYSTEM) prefix = prepared.getFirst().content();
        if (prefix != null && !prefix.isBlank()) messages.add(Message.system(prefix));
        // Older callers sometimes supplied the same prefix in both the argument and history.
        while (first < prepared.size() && prepared.get(first).role() == Message.Role.SYSTEM
                && java.util.Objects.equals(prefix, prepared.get(first).content())) first++;
        messages.addAll(prepared.subList(first, prepared.size()));
        return messages;
    }

    /**
     * Превращает разговор с инструментами в обычную переписку: assistant-вызовы
     * без слов выбрасываются, а результаты инструментов становятся репликами
     * пользователя. Для пересказа и памяти важен сам текст, а не протокол
     * вызовов — и без него шлюз принимает запрос.
     */
    static List<Message> flatten(List<Message> history) {
        List<Message> out = new ArrayList<>();
        StringBuilder toolResults = new StringBuilder();
        for (Message message : history) {
            switch (message.role()) {
                case TOOL -> appendToolResult(toolResults, message.content());
                case ASSISTANT -> {
                    flushToolResults(out, toolResults);
                    if (message.content() != null && !message.content().isBlank()) {
                        out.add(Message.assistant(message.content()));
                    }
                }
                case USER -> {
                    flushToolResults(out, toolResults);
                    addUser(out, message.content());
                }
                default -> {
                    flushToolResults(out, toolResults);
                    out.add(message);
                }
            }
        }
        flushToolResults(out, toolResults);
        return out;
    }

    private static void appendToolResult(StringBuilder pending, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        if (!pending.isEmpty()) {
            pending.append("\n\n");
        }
        pending.append(content.strip());
    }

    private static void flushToolResults(List<Message> out, StringBuilder pending) {
        if (pending.isEmpty()) {
            return;
        }
        addUser(out, pending.toString());
        pending.setLength(0);
    }

    /** Подряд идущие реплики пользователя склеиваются: шлюзы любят чередование. */
    private static void addUser(List<Message> out, String content) {
        if (content == null || content.isBlank()) {
            return;
        }
        if (!out.isEmpty() && out.getLast().role() == Message.Role.USER) {
            Message last = out.removeLast();
            out.add(Message.user(last.content() + "\n\n" + content));
        } else {
            out.add(Message.user(content));
        }
    }

    @Override
    public String describeImage(String model, String systemPrompt, String context, byte[] image) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);

        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);

        // картинка идёт отдельной частью сообщения, а не тегом внутри текста:
        // так её видит любой OpenAI-совместимый шлюз. Границы вложения при этом
        // всё равно называются словами: иначе при нескольких картинках непонятно,
        // где кончается одна и начинается другая
        ObjectNode userMessage = messages.addObject();
        userMessage.put("role", "user");
        var parts = userMessage.putArray("content");
        parts.addObject().put("type", "text").put("text", context);
        parts.addObject().put("type", "text").put("text", "<attachments>");
        addImage(parts, new Message.Attachment(mimeOf(image), image));
        parts.addObject().put("type", "text").put("text", "</attachments>");

        // Зрение — вспомогательное: лучше быстро остаться без описания
        // картинки, чем держать весь ход минуту (и ещё столько же на повтор).
        String response = withKeys(config.baseUrl(), keys, true, "chat/completions", body,
                Duration.ofSeconds(60), 2);
        try {
            JsonNode root = mapper.readTree(response);
            validateToolBatch(root);
            ChatResponse parsed = mapper.treeToValue(root, ChatResponse.class);
            return parsed == null || parsed.truncated() || !parsed.toolCalls().isEmpty() ? "" : parsed.text();
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось разобрать описание картинки", e);
        }
    }

    /** Повторные эмбеддинги одного текста в памяти процесса — без сети и расхода.
     *  Ключ — сам текст (после той же обрезки, что уходит на провод). */
    private final java.util.Map<String, double[]> embeddingCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_EMBEDDING_CACHE = 4096;

    /** Накопленные токены эмбеддингов: usage.total_tokens ответа /embeddings. */
    private final java.util.concurrent.atomic.AtomicLong embeddingTokens =
            new java.util.concurrent.atomic.AtomicLong();

    @Override
    public long drainEmbeddingTokens() {
        return embeddingTokens.getAndSet(0);
    }

    @Override
    public double[] embedding(String input) {
        String key = input == null || input.isBlank() ? " " : trimmed(input);
        double[] cached = embeddingCache.get(key);
        if (cached != null) return cached.clone();
        ObjectNode body = mapper.createObjectNode();
        body.put("model", embedding.model());
        // пустую строку эндпоинт не принимает, а пустой текст встречается
        body.put("input", key);

        String response = withKeys(embedding.baseUrl(), embeddingKeys, false, "embeddings", body,
                Duration.ofMinutes(2), MAX_ATTEMPTS);
        try {
            JsonNode root = mapper.readTree(response);
            if (root == null) {
                throw new IllegalStateException("Эндпоинт вернул пустой ответ эмбеддинга");
            }
            long spent = root.path("usage").path("total_tokens").asLong(0);
            if (spent > 0) embeddingTokens.addAndGet(spent);
            JsonNode vector = root.path("data").path(0).path("embedding");
            if (!vector.isArray() || vector.isEmpty()) {
                throw new IllegalStateException("Эндпоинт не вернул непустой вектор эмбеддинга");
            }
            double[] result = new double[vector.size()];
            for (int i = 0; i < result.length; i++) {
                JsonNode value = vector.get(i);
                if (!value.isNumber() || !Double.isFinite(value.doubleValue())) {
                    throw new IllegalStateException("Эндпоинт вернул некорректное значение эмбеддинга");
                }
                result[i] = value.doubleValue();
            }
            if (java.util.Arrays.stream(result).allMatch(value -> value == 0)) {
                throw new IllegalStateException("Эндпоинт вернул нулевой вектор эмбеддинга");
            }
            if (embeddingCache.size() >= MAX_EMBEDDING_CACHE) embeddingCache.clear();
            embeddingCache.put(key, result.clone());
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось разобрать эмбеддинг", e);
        }
    }

    /** Короткая версия тела ответа для журнала: без простыни на пол-экрана. */
    private static String abbreviate(String body) {
        if (body == null) {
            return "";
        }
        String text = body.replaceAll("\\s+", " ").strip();
        // тело ответа — чужой текст: head не оставляет полусуррогата эмодзи
        return text.length() > 300 ? ru.rainedev.raine.phone.ControlMarkers.head(text, 300) + "…" : text;
    }

    /**
     * У модели эмбеддингов свой предел длины, и превышение она встречает
     * отказом, а не усечением: вектор не считается, и на той стороне просто
     * ничего не вспоминается. Лучше посчитать вектор по началу текста,
     * чем не посчитать вовсе.
     */
    private static String trimmed(String input) {
        if (input.length() <= MAX_EMBEDDING_CHARS) {
            return input;
        }
        String prefix = ru.rainedev.raine.phone.ControlMarkers.head(input, MAX_EMBEDDING_CHARS);
        log.debug("Текст для вектора длиннее допустимого, обрезан: {} → {} символов",
                input.length(), prefix.length());
        return prefix;
    }

    private String post(String baseUrl, String apiKey, String path, ObjectNode body, Duration timeout) {
        return post(baseUrl, apiKey, path, body, timeout, MAX_ATTEMPTS);
    }

    /**
     * Запрос с перебором ключей. Отказ по балансу или доступу (401/402,
     * биллинговый 403) относится к ключу, а не к модели: ключ остывает в
     * {@code blocked} на {@link #BLOCKED_TTL}, и тот же запрос уходит
     * следующим. Обходим в порядке конфига, чтобы после истечения блокировки
     * основной ключ снова пробовался первым.
     * <p>
     * Остывшие ключи в запросе не участвуют вовсе: когда мертвы все, ошибка
     * возвращается сразу — без сети и без строки в журнале на каждый вызов.
     */
    private String withKeys(String baseUrl, List<String> keys, boolean rememberActive,
                            String path, ObjectNode body, Duration timeout, int attempts) {
        RuntimeException last = null;
        for (int index = 0; index < keys.size(); index++) {
            String key = keys.get(index);
            Block cooling = blocked.get(withSlash(baseUrl) + "|" + (key == null ? "" : key));
            if (cooling != null && System.currentTimeMillis() < cooling.until()) {
                last = cooling.failure();
                continue;
            }
            try {
                String response = post(baseUrl, key, path, body, timeout, attempts);
                if (rememberActive && index != activeKey) {
                    log.info("Модель отвечает ключом #{} из {}", index + 1, keys.size());
                    activeKey = index;
                }
                return response;
            } catch (LlmFailure failure) {
                if (!failure.requiresOperator() || keys.size() == 1) {
                    throw failure;   // смена ключа здесь не поможет
                }
                last = failure;
                log.warn("Ключ #{} из {} отказал ({})", index + 1, keys.size(), failure.getMessage());
            }
        }
        if (last == null) {
            throw new LlmFailure(402, "Все ключи модели отказали");
        }
        throw last;
    }

    private String post(String baseUrl, String apiKey, String path, ObjectNode body, Duration timeout,
                        int maxAttempts) {
        // блокировка по аккаунту: адрес + ключ. Разные провайдеры (зрение,
        // эмбеддинги) не глушат друг друга, а один шлюз — глушится целиком
        String blockKey = withSlash(baseUrl) + "|" + (apiKey == null ? "" : apiKey);
        Block blockedNow = blocked.get(blockKey);
        if (blockedNow != null) {
            if (System.currentTimeMillis() < blockedNow.until()) throw blockedNow.failure();
            // remove(key, value), а не remove(key): другой поток мог уже
            // положить свежую блокировку, и слепое удаление стирало бы её
            blocked.remove(blockKey, blockedNow);   // срок истёк — пробуем снова
        }
        HttpRequest request;
        try {
            String payload = mapper.writeValueAsString(body);
            // Размер запроса стоит видеть: на очень больших шлюзы отвечают
            // 502/504, и без этой строки в логе причина неочевидна.
            int kilobytes = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length / 1024;
            if (kilobytes > LARGE_REQUEST_KB) {
                log.warn("Большой запрос к модели: {} КБ — шлюз может ответить 502/504", kilobytes);
            } else {
                log.debug("Запрос к модели: {} КБ", kilobytes);
            }
            var builder = HttpRequest.newBuilder(URI.create(withSlash(baseUrl) + path))
                    .header("Content-Type", "application/json")
                    // у локального эмбеддера ключа может не быть: на пустой Bearer
                    // некоторые прокси отвечают отказом
                    .timeout(timeout)
                    .POST(HttpRequest.BodyPublishers.ofString(payload));
            if (apiKey != null && !apiKey.isBlank()) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            // Стабильный идентификатор сессии помогает шлюзу вести запросы одного
            // разговора к тому же узлу — от этого зависит попадание в кэш префикса.
            builder.header("x-session-id", sessionId);
            request = builder.build();
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось собрать запрос", e);
        }

        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpResponse<String> response = sender.send(request);
                if (response.statusCode() / 100 == 2) {
                    // Некоторые шлюзы кладут ошибку в тело при HTTP 200
                    // (наблюдалось: supplier_unavailable/malformed_tool_call
                    // со status 502). Без разбора такой ответ выходил из
                    // цикла повторов и ротации ключей как «успех».
                    LlmFailure embedded = embeddedFailure(response.body());
                    if (embedded == null) {
                        return response.body();
                    }
                    if (!embedded.retryable()) {
                        if (embedded.requiresOperator()) {
                            blocked.put(blockKey, new Block(embedded,
                                    System.currentTimeMillis() + BLOCKED_TTL.toMillis()));
                        }
                        throw embedded;
                    }
                    lastFailure = embedded;
                    if (attempt < maxAttempts) {
                        Duration delay = Duration.ofSeconds(2L * attempt);
                        log.warn("Эндпоинт ответил 200 с ошибкой: {} — повтор через {} с",
                                abbreviate(response.body()), delay.toSeconds());
                        pause.accept(delay);
                        continue;
                    }
                    throw embedded;
                }
                LlmFailure failure = new LlmFailure(response.statusCode(),
                        "Ошибка эндпоинта (%d): %s".formatted(response.statusCode(), abbreviate(response.body())));
                if (!failure.retryable()) {
                    if (failure.requiresOperator()) {
                        blocked.put(blockKey, new Block(failure,
                                System.currentTimeMillis() + BLOCKED_TTL.toMillis()));
                    }
                    throw failure;
                }
                lastFailure = failure;
                if (attempt < maxAttempts) {
                    Duration delay = retryDelay(response.headers().firstValue("Retry-After").orElse(""), attempt);
                    // Тело ответа нужно в логе: по одному коду 400 не понять,
                    // что именно не понравилось провайдеру.
                    log.warn("Эндпоинт {}: {} — повтор через {} с", response.statusCode(),
                            abbreviate(response.body()), delay.toSeconds());
                    pause.accept(delay);
                    continue;
                }
            } catch (ru.rainedev.raine.storage.BoundedRead.TooLargeException tooLarge) {
                // Тело больше лимита — повтор тем же запросом не лечится
                throw new LlmFailure(502, "Эндпоинт вернул слишком большое тело: " + tooLarge.getMessage());
            } catch (IOException e) {
                lastFailure = new UncheckedIOException("Сеть недоступна", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Запрос прерван", e);
            }

            if (attempt < maxAttempts) {
                log.warn("Попытка {} из {} не удалась: {}", attempt, maxAttempts, lastFailure.getMessage());
                pause.accept(Duration.ofSeconds(2L * attempt));
            }
        }
        throw lastFailure;
    }

    /**
     * «HTTP 200, а внутри error» — не успех: разбираем как LlmFailure, чтобы
     * сработали повторы и ротация ключей. Некоторые шлюзы так отдают 502/429.
     */
    private LlmFailure embeddedFailure(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return embeddedFailure(mapper.readTree(body));
        } catch (IOException notJson) {
            return null;
        }
    }

    /** Одна классификация ошибок шлюза для чата, векторов и распознавания речи. */
    public static LlmFailure embeddedFailure(JsonNode root) {
        if (root == null) return null;
        JsonNode error = root.path("error");
        if (error.isMissingNode() || error.isNull() || error.isTextual() && error.asText().isBlank()) {
            error = root.path("choices").path(0).path("error");
        }
        if (error.isMissingNode() || error.isNull() || error.isTextual() && error.asText().isBlank()) {
            return null;
        }
        int status = error.path("status").asInt(0);
        String code = error.path("code").asText("").toLowerCase(java.util.Locale.ROOT);
        String type = error.path("type").asText("").toLowerCase(java.util.Locale.ROOT);
        if (code.equals("invalid_api_key") || type.equals("invalid_api_key")) {
            status = 401;
        } else if (code.contains("insufficient_quota") || type.equals("insufficient_quota")) {
            status = 402;
        } else if (status < 400 || status > 599) {
            int numericCode = error.path("code").asInt(0);
            if (numericCode >= 400 && numericCode <= 599) status = numericCode;
            else if (code.contains("rate_limit") || code.contains("overloaded")) status = 429;
            else status = 502;
        }
        return new LlmFailure(status, "Шлюз вернул ошибку в ответе: " + abbreviate(error.toString()));
    }

    static Duration retryDelay(String header, int attempt) {
        long seconds = 2L * attempt;
        try { seconds = Math.max(seconds, Long.parseLong(header.strip())); }
        catch (NumberFormatException ignored) {
            try {
                var date = java.time.ZonedDateTime.parse(header, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
                seconds = Math.max(seconds, Duration.between(java.time.Instant.now(), date.toInstant()).toSeconds());
            } catch (java.time.format.DateTimeParseException invalid) { /* use backoff */ }
        }
        // больше двух минут ждать Retry-After нельзя: разговор остынет
        return Duration.ofSeconds(Math.clamp(seconds, 1, 120));
    }

    private static String withSlash(String url) {
        return url.endsWith("/") ? url : url + "/";
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ожидание прервано", e);
        }
    }

    private static String mimeOf(byte[] b) {
        if (b.length >= 12 && b[0] == 0x52 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x46
                && b[8] == 0x57 && b[9] == 0x45 && b[10] == 0x42 && b[11] == 0x50) {
            return "image/webp";
        }
        if (b.length >= 4 && (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47) {
            return "image/png";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) {
            return "image/jpeg";
        }
        if (b.length >= 3 && b[0] == 0x47 && b[1] == 0x49 && b[2] == 0x46) {
            return "image/gif";
        }
        return "image/jpeg";
    }
}
