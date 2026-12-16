package ru.rainedev.raine.image;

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
 * Делает снимок по пожеланию: превращает его в задание для рисующей модели,
 * получает картинку и сам решает, годится ли она.
 * <p>
 * Проверка нужна потому, что рисующие модели регулярно выдают лишние пальцы
 * и сломанные позы. Отправить такое — хуже, чем не отправить ничего.
 */
public final class ImageGenerator {

    private static final Logger log = LoggerFactory.getLogger(ImageGenerator.class);

    /**
     * Промпт-инженер лежит в файлах рядом с остальными промптами: его правят
     * без пересборки, как и всё остальное.
     * <p>
     * Два варианта: для чекпойнтов Stable Diffusion — теги с весами, для
     * grok-imagine и прочих шлюзов — связное описание кадра. Разница в
     * качестве заметная: развёрнутое описание со светом, оптикой и цветом
     * выходит сильно ближе к тому, что выдаёт сама ChatGPT.
     */
    private static final String ENGINEER_NATURAL = "prompt_engineer.md";
    private static final String ENGINEER_KEYWORDS = "prompt_engineer_sd.md";

    /**
     * Черты лица и волос — словами. Их получает контроль качества (он видит
     * кадр без референса) и рисующая модель, если у её бэкенда референса нет.
     */
    private static final String IDENTITY_FILE = "photo_identity.md";

    /**
     * Единый источник рисовки. Раздел «Style anchor» без изменений идёт
     * в запрос после сцены, независимо от текста, который составил инженер.
     */
    private static final String STYLE_FILE = "photo_style.md";
    private static final String STYLE_ANCHOR_HEADER = "# Style anchor";
    private static final String KEYWORD_ANCHOR_HEADER = "# Keyword anchor";

    /**
     * Сколько слов допустимо в задании. У чекпойнта длинный промпт размывает
     * облик, у шлюзов наоборот — детали работают в плюс.
     */
    private static final int MAX_KEYWORD_WORDS = 80;
    private static final int MAX_NATURAL_WORDS = 90;

    private static final String QUALITY_GATE = """
            You are an image quality gate for a single casual phone photograph. Compare the candidate with
            the requested shot and the supplied continuity details. Describe one visible issue that matters
            at normal viewing size. Use the actual crop, distance, light and focus when judging fine detail.

            Reject for a clear discrepancy in one of these areas:
            - The main subject, camera viewpoint, or requested scene is visibly wrong. In an off-camera shot
              the character stays out of the picture and reflections. A front-camera selfie excludes the
              capturing phone. A mirror shot shows a compatible camera position, hand and reflected scene.
            - Visible geometry is broken. Examples include duplicated features, a disconnected limb, fused
              fingers, an impossible grip, contact shadows in the wrong place, or footwear reduced to an
              undefined mass where the camera should resolve the sole and shape. Judge only visible parts.
            - The portrait clearly reads as someone else, a minor, or a visibly different outfit. Use the
              visible bangs, hair colour and length, eyes, nose, lips and jaw together to check continuity.
              The same person can look different while turning, smiling, wearing her hair up or standing
              in low light. For distant or turned figures, use the features that can actually be seen.
            - The rendering reads as illustration, polished advertising, or heavy beauty retouching. Look
              for a conspicuous waxy face, glossy material that should be matte, smeared foreground detail,
              inconsistent illumination, or a conspicuous sharpening halo. A level and clean daylight phone
              photo is plausible. Mild sensor noise, dark corners, clutter, shallow foreground softness,
              foreshortening, a cropped hand, and a quiet expression can all fit the scene.

            If the verdict is uncertain at the given size and crop, accept it. On rejection give the local
            change that would fix the largest problem while keeping the rest of the shot.

            Answer with exactly two lines:
            VERDICT: OK or REJECT
            FEEDBACK: <one actionable sentence for a rejection, otherwise empty>""";

    /** Не убирается ни при каких настройках. */
    private static final String HARD_NEGATIVE = "child, kid, teen, loli, shota";

    /**
     * Тот же запрет, но без терминов, на которые спотыкаются фильтры
     * контент-шлюзов: у аниме-чекпойнтов эти слова обязательны, а шлюз
     * вместо картинки отвечает отказом.
     */
    private static final String HARD_NEGATIVE_SAFE = "child, kid, teenager, young";

    /** Столько раз просим модель укоротить задание, прежде чем обрезать самим. */
    private static final int SHORTEN_ATTEMPTS = 2;

    private final ImageClient horde;
    private final LlmClient llm;
    /** Клиент смотрения снимков: тот же, что у Vision (отдельный провайдер зрения, если задан в конфиге). */
    private final LlmClient visionClient;
    private final Prompts prompts;
    private final Path gallery;
    private final String characterName;
    private final String visionModel;
    private final int maxTrials;

    /**
     * Съёмка идёт одна за раз. Очередь бывает занята десятками минут, и без
     * этого запрета она, не дождавшись, запускает вторую работу поверх первой:
     * оба задания стоят очков, а нужен один снимок.
     */
    private final java.util.concurrent.atomic.AtomicBoolean busy =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Внутренний потолок попыток съёмки: конфигом больше не задаётся. */
    public static final int MAX_TRIALS = 3;

    public ImageGenerator(ImageClient horde, LlmClient llm, Prompts prompts, Path gallery,
                          String characterName, String visionModel) {
        this(horde, llm, prompts, gallery, characterName, visionModel, MAX_TRIALS);
    }

    public ImageGenerator(ImageClient horde, LlmClient llm, Prompts prompts, Path gallery,
                          String characterName, String visionModel, int maxTrials) {
        this(horde, llm, null, prompts, gallery, characterName, visionModel, maxTrials);
    }

    /** С отдельным клиентом зрения: контроль качества смотрит тем же провайдером, что и Vision. */
    public ImageGenerator(ImageClient horde, LlmClient llm, LlmClient visionClient, Prompts prompts, Path gallery,
                          String characterName, String visionModel) {
        this(horde, llm, visionClient, prompts, gallery, characterName, visionModel, MAX_TRIALS);
    }

    public ImageGenerator(ImageClient horde, LlmClient llm, LlmClient visionClient, Prompts prompts, Path gallery,
                          String characterName, String visionModel, int maxTrials) {
        this.horde = horde;
        this.llm = llm;
        this.visionClient = visionClient == null ? llm : visionClient;
        this.prompts = prompts;
        this.gallery = gallery;
        this.characterName = characterName;
        // пустая vision_model — штатное «нативное зрение»: смотреть должна
        // главная модель. Без этого в запрос уходил model="" → 400 → контроль
        // качества снимков молча не работал никогда при дефолтном конфиге
        this.visionModel = visionModel == null || visionModel.isBlank() ? this.visionClient.modelName() : visionModel;
        this.maxTrials = Math.max(1, maxTrials);
    }

    public boolean isAvailable() {
        return horde.isAvailable();
    }

    private record Prompt(String positive, String negative) {}

    /** Immutable snapshot: changing outfits while rendering never changes a queued shot. */
    public record Shot(String wish, boolean selfInFrame, String outfit) {
        public Shot {
            java.util.Objects.requireNonNull(wish);
            java.util.Objects.requireNonNull(outfit);
        }
    }

    private record Look(String anchor, String identity, String engineer) {}

    public boolean isBusy() {
        return busy.get();
    }

    /**
     * Снимает в фоне. Ожидание в очереди доходит до часа, и держать ради этого
     * весь разговор нельзя: пока рисуется, она должна жить обычной жизнью.
     *
     * @param onReady   вызовется с готовым файлом
     * @param onFailure вызовется с причиной, если не вышло
     * @return false, если съёмка уже идёт
     */
    public boolean takeInBackground(String wish, java.util.function.Consumer<Path> onReady,
                                    java.util.function.Consumer<String> onFailure) {
        return takeInBackground(new Shot(wish, false, ""), onReady, onFailure);
    }

    public boolean takeInBackground(Shot shot, java.util.function.Consumer<Path> onReady,
                                    java.util.function.Consumer<String> onFailure) {
        if (!busy.compareAndSet(false, true)) {
            return false;
        }
        Thread.ofVirtual().name("raine-camera").start(() -> {
            Path file;
            try {
                // замок уже взят здесь; take(shot) стал бы вторым compareAndSet
                // поверх занятого флага и падал бы «снимок уже делается»
                file = takeUnlocked(shot);
            } catch (RuntimeException | Error e) {
                // Error тоже обязан отпустить busy: иначе OOM в генерации
                // навсегда запирал бы камеру до рестарта процесса
                log.warn("Снимок не получился: {}", e.getMessage());
                try {
                    onFailure.accept(e.getMessage());
                } finally {
                    busy.set(false);
                }
                return;
            }
            // колбэк отдельно от генерации: его сбой не значит, что снимок не вышел
            try {
                onReady.accept(file);
            } catch (RuntimeException e) {
                log.warn("Снимок готов, но обработчик упал: {}", e.getMessage());
            } finally {
                busy.set(false);
            }
        });
        return true;
    }

    /** @return файл в галерее */
    public Path take(Shot shot) {
        // прямой вызов тоже обязан ждать освобождения: без флага параллельная
        // съёмка обходила бы CAS-защиту takeInBackground
        if (!busy.compareAndSet(false, true)) {
            throw new IllegalStateException("A photo is already being taken; wait for it to finish.");
        }
        try {
            return takeUnlocked(shot);
        } finally {
            busy.set(false);
        }
    }

    private Path takeUnlocked(Shot shot) {
        if (shot.selfInFrame() && shot.outfit().isBlank()) throw new IllegalArgumentException("Save your outfit first.");
        String style = prompts.load(STYLE_FILE);
        String identity = shot.selfInFrame() ? prompts.load(IDENTITY_FILE) : "";
        Look look = new Look(styleAnchor(style), identity, engineerPrompt().replace("%d", String.valueOf(maxPromptWords())));
        Prompt prompt = engineer(shot, look, "", null);
        String fixed = fixedPrompt(shot, look) + (shot.selfInFrame() ? DETAIL_TAIL : "");
        String base = keywordStyle() ? BASE_NEGATIVE : BASE_NEGATIVE_NATURAL;
        String hard = keywordStyle() ? HARD_NEGATIVE : HARD_NEGATIVE_SAFE;
        String firstFeedback = "";

        // изредка задание переписывается с нуля: если правки завели не туда,
        // выбраться из этого места удобнее заново
        int restartEvery = Math.max(2, (int) Math.round(Math.sqrt(maxTrials)));

        for (int trial = 1; trial <= maxTrials; trial++) {
            log.info("Снимок, попытка {}: {}", trial, prompt.positive());
            byte[] image;
            try {
                image = horde.generate(prompt.positive() + "\n" + fixed, join(base, prompt.negative(), hard),
                        768, 1024, 5.5, 30, shot.selfInFrame());
            } catch (RuntimeException e) {
                log.warn("Снимок не получился: {}", e.getMessage());
                if (trial == maxTrials || Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                continue;
            }

            String verdict = assess(image, shot.wish(), expectedAppearance(shot, look));
            if (verdict.isEmpty()) {
                return save(image);
            }
            log.info("Снимок забракован: {}", verdict);
            if (firstFeedback.isEmpty()) {
                // в сообщении о неудаче приводится первый отзыв: он ближе
                // к исходному пожеланию и понятнее говорит, что не так
                firstFeedback = verdict;
            }
            if (trial < maxTrials) {
                prompt = engineer(shot, look, verdict, trial % restartEvery == 0 ? null : prompt);
            }
        }
        throw new IllegalStateException("Не вышло сделать удачный снимок: " + firstFeedback
                + ". Попробуй описать снимок короче.");
    }

    /** Ответы, которыми модель отказывается смотреть, а не оценивает. */
    private static final List<String> REFUSALS = List.of(
            "i'm sorry", "i am sorry", "can't assist", "cannot assist", "can't help", "cannot help",
            "unable to assist", "i can't provide", "i cannot provide", "не могу помочь",
            "не могу выполнить", "не могу описать");

    static boolean isRefusal(String verdict) {
        String lower = verdict == null ? "" : verdict.toLowerCase(java.util.Locale.ROOT);
        return REFUSALS.stream().anyMatch(lower::contains);
    }

    /** Ключевые слова с весами — синтаксис чекпойнтов. Для шлюзов не годится. */
    private static final String BASE_NEGATIVE = "(anime:1.3), (illustration:1.2), (cartoon:1.2), 3d render, cgi, "
                + "doll face, plastic skin, airbrushed, retouched, smoothed skin, beauty filter, "
                + "blown-out skin, "
            + "red skin, pink skin, magenta color cast, oversaturated skin, stock photo, (postcard:1.2), "
            + "editorial photography, model portrait, studio lighting, professional photo, bokeh background, "
            + "portrait mode, cinematic grading, perfect makeup, (text:2), (signature:2), watermark, "
            + "deformed hands, extra fingers, "
            // «сгенерированный» вид — главная причина, по которой кадр читается
            // как ИИ, а не как снимок: кожа без пор, симметрия, глянец
            + "ai generated, ai art, digital painting, smooth skin, waxy skin, porcelain skin, flawless skin, "
            + "perfect symmetry, symmetrical face, glassy eyes, hyperdetailed, hyperrealistic render, "
            + "sharp focus everywhere, hdr, oversaturated, teal and orange, film grain filter, "
            + "spider accessories, insect jewelry, bug hair clip, spider pendant, insect charm, "
            + "glowing skin, soft glow, dreamy, ethereal, instagram filter";

    /** Естественный текст — та же мысль, но без скобочек и весов. */
    private static final String BASE_NEGATIVE_NATURAL =
            "anime, illustration, drawing, painting, 3D render, CGI, cartoon, doll face, plastic skin, "
                    + "airbrushed, retouched, smoothed skin, beauty filter, instagram filter, oversaturated, "
                    + "artificial gloss over the whole face, red skin tone, "
                    + "pink color cast, stock photo, advertising, postcard, instagram aesthetic, editorial photography, magazine quality, model portrait, professional photography, perfect composition, rule of thirds, golden ratio, leading lines, symmetrical framing, studio lighting, dramatic lighting, golden hour glow, "
                    + "portrait mode background blur, cinematic color grading, glowing light rays, bokeh balls, text, signature, watermark, "
                    + "deformed hands, extra fingers, "
                    // Конечности — самое слабое место рисующих моделей: обувь и руки
                    // схлопываются в бесформенное пятно, и это видно сразу, потому
                    // что настоящая камера на таком расстоянии всё разрешает.
                    + "mushy shoes, melted footwear, featureless boots, "
                    + "feet merged with the ground, feet merged together, extra toes, deformed feet, "
                    + "featureless hands, melted fingers, hands without knuckles, "
                    + "smudged details, undefined extremities, "
                    // Лицо «похожее, но не она» — тоже брак, а не вариант
                    + "generic face, unrecognisable face, different person, "
                    + "AI generated image, AI art, digital painting, smooth flawless skin, waxy skin, porcelain skin, "
                    + "perfect symmetry, symmetrical face, glassy eyes, hyperdetailed, hyperrealistic render, "
                    + "sharp focus across the whole frame, HDR, teal and orange grade, soft glow, dreamy, ethereal, "
                    + "spider jewelry, insect accessories, bug hair clip, spider pendant, "
                    + "glowing skin, beauty retouch";

    /** Последние уточнения для портрета. Указаны только детали, видимые в выбранном кадре. */
    private static final String DETAIL_TAIL = """

            Keep the same girl, with her own facial proportions and bangs. Resolve hands, laces and soles where
            visible at this distance. Keep contact and reflections consistent with the pose. Skin, fabric and
            hair retain their texture at the camera's resolution. Grain belongs in shadows if the light calls for it.""";

    /**
     * Хвост стиля, который дословно уходит в рисующую модель. Берётся из
     * файла стиля, чтобы правка внешнего вида не требовала пересборки.
     */
    private String styleAnchor(String style) {
        int at = style.indexOf(STYLE_ANCHOR_HEADER);
        String anchor = at < 0 ? "" : style.substring(at + STYLE_ANCHOR_HEADER.length()).strip();
        if (anchor.isBlank()) throw new IllegalStateException("Missing # Style anchor in " + STYLE_FILE);
        int keywords = style.indexOf(KEYWORD_ANCHOR_HEADER);
        if (keywordStyle() && keywords >= 0 && keywords < at) {
            String tags = style.substring(keywords + KEYWORD_ANCHOR_HEADER.length(), at).strip();
            if (!tags.isBlank()) return tags;
        }
        return anchor;
    }

    /**
     * Какой стиль промпта понимает модель: теги с весами или связный текст.
     * Резкость, с которой это надо учитывать, большая: шлюз на теги отвечает
     * «masterpiece, 8k»-магией, которая для него ничего не значит.
     */
    private boolean keywordStyle() {
        return horde.wantsKeywordPrompt();
    }

    private int maxPromptWords() {
        return keywordStyle() ? MAX_KEYWORD_WORDS : MAX_NATURAL_WORDS;
    }

    /** Промпт-инженер, загруженный с диска — правится без пересборки. */
    private String engineerPrompt() {
        try {
            return prompts.load(keywordStyle() ? ENGINEER_KEYWORDS : ENGINEER_NATURAL);
        } catch (RuntimeException e) {
            // файл мог не долететь при обновлении — берём встроенный минимум,
            // чтобы съёмка работала всегда
            log.warn("Не удалось загрузить промпт-инженера, беру встроенный: {}", e.getMessage());
            return keywordStyle()
                    ? "You are a Stable Diffusion prompt engineer. Output two lines:\nPOSITIVE: <tags>\nNEGATIVE: <tags>"
                    : "You are a photographer's assistant describing a realistic phone snapshot. "
                            + "Describe the scene in the given style. Two lines:\n"
                            + "POSITIVE: <description>\nNEGATIVE: <what must not appear>";
        }
    }

    private Prompt engineer(Shot shot, Look look, String feedback, Prompt previous) {
        boolean keywords = keywordStyle();
        int maxWords = maxPromptWords();

        StringBuilder request = new StringBuilder(fixedPrompt(shot, look));
        request.append("\n\n");
        // шлюзы (grok-imagine, DALL-E) понимают только связный текст — указываем
        // режим явно, чтобы модель писала описание кадра, а не теги
        request.append(keywords
                ? "Write scene tags for the requested photo.\n\n"
                : "Write a description of this scene as a realistic phone photograph, following the "
                        + "style given above exactly. It must read like a shot description of a real "
                        + "photo, not like a tag dump.\n\n");
        request.append("Description: ").append(shot.wish());
        if (previous != null) {
            // правим прежнее задание, а не сочиняем заново: удачные находки сохраняются
            request.append("\n\nPrevious prompt:\nPOSITIVE: ").append(previous.positive())
                    .append("\nNEGATIVE: ").append(previous.negative());
        }
        if (!feedback.isBlank()) {
            request.append("\n\nPrevious attempt was rejected: ").append(feedback);
        }

        List<Message> conversation = new java.util.ArrayList<>(List.of(Message.user(request.toString())));
        String answer = ask(conversation, look);

        String positive = line(answer, "POSITIVE:", "");
        if (positive.isBlank()) throw new IllegalStateException("The image prompt could not be prepared.");
        String negative = line(answer, "NEGATIVE:", "");

        // слишком длинное задание не обрезаем на полуслове, а просим переписать:
        // машинная обрезка отсекает половину смысла и оставляет висящую скобку
        for (int attempt = 1; attempt <= SHORTEN_ATTEMPTS && !fitsInWords(positive, negative, maxWords); attempt++) {
            log.info("Задание длинновато, прошу укоротить (попытка {})", attempt);
            conversation.add(Message.assistant(answer));
            conversation.add(Message.user(keywords
                    ? "The prompt is too long. Shorten it to %d words or less; keep the weights syntax."
                            .formatted(maxWords)
                    : "The description is too long. Shorten it to %d words or less, keeping the light, "
                                    + "camera and scene as specific as they were. "
                                    + "Cut filler, not detail."
                            .formatted(maxWords)));
            answer = ask(conversation, look);
            positive = line(answer, "POSITIVE:", positive);
            negative = line(answer, "NEGATIVE:", negative);
        }
        positive = tidy(positive, maxWords, keywords);
        negative = tidy(negative, maxWords, keywords);

        return new Prompt(positive.strip(), negative);
    }

    private String fixedPrompt(Shot shot, Look look) {
        String head = look.anchor();
        if (!shot.selfInFrame()) {
            return head + "\n" + characterName + " is behind the camera and must not appear, including in reflections.";
        }
        // Референс есть не у всякого бэкенда: Horde рисует по одному тексту, и
        // шлюз без camera_reference_image — тоже. Там облик описывается словами,
        // иначе на каждом снимке выходит другая девушка
        String who = horde.usesReference(true)
                ? "Same girl as the reference: " + characterName + ". "
                : "Fixed identity of " + characterName + ": " + look.identity().strip() + "\n";
        return head + "\n" + who + "Keep her facial proportions, hair colour, length and bangs. "
                + "Take the pose, viewpoint and setting from the requested scene. Outfit exactly:\n" + shot.outfit();
    }

    /**
     * Какой её ждут на снимке — для контрольного взгляда. Проверяющий видит
     * только готовый кадр, без референса: черты лица и волос нужны ему
     * словами, иначе «другая девушка» не с чем сравнить.
     */
    private String expectedAppearance(Shot shot, Look look) {
        String fixed = fixedPrompt(shot, look);
        if (!shot.selfInFrame() || !horde.usesReference(true)) {
            return fixed;   // без референса облик уже описан в самом промпте
        }
        return fixed + "\nFixed identity of " + characterName + ": " + look.identity();
    }

    private String ask(List<Message> conversation, Look look) {
        var response = llm.chat(look.engineer(), conversation, null);
        String answer = response.text();
        if (response.truncated() || !response.toolCalls().isEmpty() || answer.isBlank() || isRefusal(answer)) {
            throw new IllegalStateException("The image prompt could not be prepared.");
        }
        return answer;
    }

    private static boolean fitsInWords(String positive, String negative, int maxWords) {
        return words(positive) <= maxWords && words(negative) <= maxWords;
    }

    private static int words(String prompt) {
        return prompt.isBlank() ? 0 : prompt.strip().split("\\s+").length;
    }

    /** @return пусто, если снимок годится, иначе — что не так */
    private String assess(byte[] image, String wish, String appearance) {
        try {
            String verdict = visionClient.describeImage(visionModel, QUALITY_GATE,
                    "<character>\n%s\n</character>\n<wanted>\n%s\n</wanted>".formatted(appearance, wish), image);
            if (verdict == null || verdict.isBlank()) {
                return "";   // проверяющий промолчал — не повод жечь ещё одну генерацию
            }
            if (isRefusal(verdict) && !verdict.toUpperCase(java.util.Locale.ROOT).contains("VERDICT:")) {
                // «я не могу это смотреть» — это отказ проверять, а не изъян снимка.
                // Принять его за брак значит выбросить готовую картинку и встать
                // в очередь заново, на второй час
                log.info("Проверяющий отказался смотреть — принимаю снимок как есть");
                return "";
            }
            // вердикт идёт первым словом строки, но модель дописывает точку
            // или пояснение: «VERDICT: OK — свет нормальный» — это «OK»,
            // а не брак: иначе годный снимок уезжал бы в перегенерацию.
            // Кириллическое «ОК» тоже годный ответ: replaceAll("[^A-Z]") его
            // вырезал и превращал в брак
            String raw = line(verdict, "VERDICT:", "").strip().toUpperCase(java.util.Locale.ROOT);
            String firstWord = raw.split("\\s+")[0].replaceAll("[^\\p{L}]", "");
            if (firstWord.equals("OK") || firstWord.equals("OKAY") || firstWord.equals("PASS")
                    || firstWord.equals("ОК") || firstWord.equals("ГОДЕН")) {
                return "";
            }
            // пустое значение после маркера: вердикт мог уйти следующей строкой
            if (firstWord.isEmpty()) {
                for (String line : verdict.lines().toList()) {
                    String candidate = line.strip().toUpperCase(java.util.Locale.ROOT)
                            .replaceAll("[^\\p{L}]", "");
                    if (candidate.equals("OK") || candidate.equals("ОК")
                            || candidate.equals("OKAY") || candidate.equals("ГОДЕН")
                            || candidate.equals("PASS")) {
                        return "";
                    }
                }
            }
            return line(verdict, "FEEDBACK:", verdict.strip());
        } catch (RuntimeException e) {
            log.warn("Проверить снимок не вышло, принимаю как есть: {}", e.getMessage());
            return "";
        }
    }

    private Path save(byte[] image) {
        if (image == null || image.length == 0) {
            // пустой ответ шлюза не должен превращаться в «снимок готов»
            // с 0-байтным файлом в галерее
            throw new IllegalStateException("Снимок пустой — сохранять нечего");
        }
        try {
            Files.createDirectories(gallery);
            Path file = gallery.resolve(System.currentTimeMillis() + "-" + java.util.UUID.randomUUID() + extensionOf(image));
            Files.write(file, image);
            log.info("Снимок сохранён: {}", file.getFileName());
            return file;
        } catch (IOException e) {
            throw new IllegalStateException("Снимок не сохранился", e);
        }
    }

    /**
     * Приводит задание в порядок: запятая после весовых групп и обрезка до
     * разумной длины. Длинные задания размывают облик персонажа — модель
     * начинает рисовать кого-то другого.
     */
    private static String tidy(String prompt, int maxWords, boolean keywords) {
        // запятая после весовой группы нужна только в keyword-режиме: в прозе
        // она калечила текст («(softly) and» → «(softly), and»)
        String result = keywords ? prompt.replace(") ", "), ") : prompt;
        String[] words = result.split("\\s+");
        if (words.length > maxWords) {
            // режем по границе токена, не разрывая весовую группу в скобках
            StringBuilder out = new StringBuilder();
            int depth = 0;
            int used = 0;
            for (String word : words) {
                if (used >= maxWords && depth == 0) {
                    break;
                }
                if (out.length() > 0) out.append(' ');
                out.append(word);
                used++;
                depth += count(word, '(') - count(word, ')');
                if (depth < 0) depth = 0;
            }
            // незакрытая группа в конце — отбрасываем хвост до ВНЕШНЕЙ
            // открывающей скобки. lastIndexOf('(') находил внутреннюю,
            // возможно уже закрытую, и результат оставался несбалансированным.
            result = out.toString();
            int outerOpen = -1;
            int scanDepth = 0;
            for (int i = 0; i < result.length(); i++) {
                char c = result.charAt(i);
                if (c == '(') {
                    if (scanDepth == 0) outerOpen = i;
                    scanDepth++;
                } else if (c == ')') {
                    scanDepth = Math.max(0, scanDepth - 1);
                }
            }
            if (depth > 0 && outerOpen >= 0) {
                result = result.substring(0, outerOpen).strip();
            }
        }
        return result;
    }

    private static int count(String text, char c) {
        int total = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == c) total++;
        }
        return total;
    }

    private static String extensionOf(byte[] image) {
        if (image != null && image.length >= 8
                && (image[0] & 0xFF) == 0x89 && image[1] == 'P' && image[2] == 'N' && image[3] == 'G') {
            return ".png";
        }
        if (image != null && image.length >= 3
                && (image[0] & 0xFF) == 0xFF && (image[1] & 0xFF) == 0xD8 && (image[2] & 0xFF) == 0xFF) {
            return ".jpg";
        }
        if (image != null && image.length >= 6 && image[0] == 'G' && image[1] == 'I' && image[2] == 'F') {
            return ".gif";
        }
        return ".webp";
    }

    private static String line(String text, String marker, String fallback) {
        if (text == null) {
            return fallback;
        }
        java.util.List<String> lines = text.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.strip().toUpperCase(java.util.Locale.ROOT).startsWith(marker)) {
                String value = line.strip().substring(marker.length()).strip();
                if (!value.isEmpty()) {
                    return value;
                }
                // Модель иногда пишет "POSITIVE:" и продолжает следующей
                // строкой: пустое значение не должно ронять весь снимок.
                for (int j = i + 1; j < lines.size(); j++) {
                    String next = lines.get(j).strip();
                    if (next.isEmpty()) {
                        continue;
                    }
                    String upper = next.toUpperCase(java.util.Locale.ROOT);
                    if (upper.startsWith("POSITIVE:") || upper.startsWith("NEGATIVE:")
                            || upper.startsWith("VERDICT:") || upper.startsWith("FEEDBACK:")) {
                        break;
                    }
                    return next;
                }
            }
        }
        return fallback;
    }

    private static String join(String... parts) {
        return String.join(", ", java.util.Arrays.stream(parts).filter(p -> p != null && !p.isBlank()).toList());
    }
}
