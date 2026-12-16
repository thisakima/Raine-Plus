package ru.rainedev.raine.memory;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

/**
 * Достаёт из дневника то, что относится к текущему разговору.
 * <p>
 * Порог близости плавающий. Пустой дневник и дневник на тысячу записей требуют
 * разной строгости, а какой она должна быть — заранее неизвестно. Поэтому порог
 * подстраивается сам: ничего не нашлось — опускается, набралось с избытком —
 * поднимается до близости последней влезшей записи.
 */
public final class DiaryMemory implements Memory {

    private static final Logger log = LoggerFactory.getLogger(DiaryMemory.class);

    private static final String TAG = "your_diary_page additional_context just_for_reasoning no_plagiarism no_copy";

    /** Сколько последних сообщений описывают «о чём сейчас речь». */
    private static final int CONTEXT_DEPTH = 3;

    /**
     * Сколько букв запроса переживает дорогу до модели эмбеддингов. Её предел —
     * 8192 токена, на кириллице это примерно вдвое меньше букв, чем кажется,
     * поэтому берём с запасом.
     */
    private static final int MAX_TOPIC_CHARS = 8_000;

    /** Внутренние константы памяти: конфигом больше не задаются — это не
     *  поведение, а экономика контекста. Значения прежних дефолтов конфига. */
    public static final int MAX_INJECTION_LENGTH = 4000;
    public static final double MIN_RELATEDNESS = 0.80;

    private final Diary diary;
    private final LlmClient llm;
    private final int maxLength;
    /**
     * Ниже этой близости запись не вспоминается, как бы ни просел плавающий
     * порог. Без нижней границы пустой или разрозненный дневник утягивает
     * планку в ноль, и в разговор начинает лезть что попало.
     */
    private final double floor;

    // volatile и конкурентный набор: recall() живёт на потоке цикла, а forget()
    // дергается с потока прощального сохранения, когда цикл не успел остановиться
    private volatile double threshold = 0.5;

    /**
     * Что уже подмешано в этот разговор. По отпечаткам, а не поиском подстроки:
     * подстрока находится и внутри чужой цитаты, и тогда запись считается
     * вспомненной, хотя её никто не вспоминал.
     */
    private final java.util.Set<Long> injected = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public DiaryMemory(Diary diary, LlmClient llm) {
        this.diary = diary;
        this.llm = llm;
        this.maxLength = MAX_INJECTION_LENGTH;
        this.floor = MIN_RELATEDNESS;
    }

    /** Совместимость с тестами: явный лимит инъекции; пол — прежняя семантика
     *  трёхаргументного конструктора (0.0), чтобы плавающий порог мог падать. */
    public DiaryMemory(Diary diary, LlmClient llm, int maxLength) {
        this.diary = diary;
        this.llm = llm;
        this.maxLength = maxLength;
        this.floor = 0.0;
    }

    /** Совместимость с тестами: явный порог пола. */
    public DiaryMemory(Diary diary, LlmClient llm, int maxLength, double floor) {
        this.diary = diary;
        this.llm = llm;
        this.maxLength = maxLength;
        this.floor = floor;
    }

    public double threshold() {
        return threshold;
    }

    /** Совместимость: лимиты теперь константы, вызов игнорируется. */
    public void limits(int maxLength, double floor) {
        // намеренно пусто: значения заданы константами класса
    }

    @Override
    public String recall(List<Message> recentContext) {
        if (diary.isEmpty() || maxLength <= 0 || recentContext.isEmpty()) {
            return "";
        }

        double[] vector;
        long askedAt = System.currentTimeMillis();
        try {
            vector = llm.embedding(topicOf(recentContext));
        } catch (RuntimeException e) {
            // без воспоминаний разговор беднее, но продолжается
            log.warn("Не удалось посчитать вектор запроса: {}", e.getMessage());
            return "";
        }
        // пустой вектор для query() значит «покажи всё»: в обычном вспоминании
        // это не запрос, а сбой эндпоинта, и подмешивать весь дневник нельзя
        if (vector == null || vector.length == 0) {
            log.warn("Эндпоинт не вернул вектор запроса — воспоминаний не будет");
            return "";
        }

        long vectorMillis = System.currentTimeMillis() - askedAt;
        long searchedAt = System.currentTimeMillis();
        java.util.List<Diary.Match> matches = diary.query(vector);
        log.debug("Вектор запроса {} мс, поиск по {} записям {} мс",
                vectorMillis, matches.size(), System.currentTimeMillis() - searchedAt);

        StringBuilder recalled = new StringBuilder();
        double bar = Math.max(floor, threshold);
        // Выдача query() отсортирована по ranking (близость с тускнением),
        // а порог применяется к чистой близости. Первая слабая запись в этом
        // порядке не значит, что дальше порог не пройдёт никакая: старая
        // точная запись может стоять ниже свежей неточной. Поэтому сначала
        // проверяем, есть ли проходящие, а не обрываем перебор на первой
        // слабой. «Ничего не нашлось» для снижения порога — это когда не
        // прошла ни одна запись; уже подмешанные (injected) сюда не относятся.
        boolean anyPassing = false;
        double best = Double.NEGATIVE_INFINITY;
        for (Diary.Match match : matches) {
            double relatedness = match.relatedness();
            if (Double.isFinite(relatedness) && relatedness > best) {
                best = relatedness;
            }
            if (relatedness >= bar) {
                anyPassing = true;
            }
        }
        if (!anyPassing) {
            if (Double.isFinite(best)) {
                // планка завышена — опускаем её к тому, что реально есть
                threshold = Math.max(floor, 0.05 + 0.9 * best);
                log.debug("Ничего не вспомнилось, порог снижен до {}", threshold);
            }
            return "";
        }
        String openTag = "<" + TAG + ">\n";
        String closeTag = "\n</" + TAG + ">\n";
        for (Diary.Match match : matches) {
            // !(>=) вместо (<): запись с нечисловой близостью тоже не проходит
            if (!(match.relatedness() >= bar)) {
                continue;
            }
            // Проверка ДО добавления, но с учётом длины самой записи: одна
            // огромная запись иначе вставлялась целиком и выводила блок далеко
            // за maxLength (у дневника записи бывают по 8000 знаков).
            int room = maxLength - recalled.length();
            int bodyRoom = room - openTag.length() - closeTag.length();
            if (bodyRoom <= 1) {
                // набралось с избытком — впредь спрашиваем строже
                threshold = Math.max(floor, match.relatedness());
                break;
            }
            long fingerprint = Fingerprint.of(match.entry().body());
            if (injected.contains(fingerprint)) {
                continue;
            }
            // take() пишет на диск и может упасть: отметку о вставке ставим
            // только после успеха, иначе запись навсегда выпадет из контекста.
            DiaryEntry entry = diary.take(match);
            if (entry == null) continue;
            injected.add(fingerprint);
            String body = entry.body();
            if (body.length() > bodyRoom) {
                // head не оставляет полусуррогата эмодзи на границе
                body = ru.rainedev.raine.phone.ControlMarkers.head(body, bodyRoom - 1) + "…";
            }
            recalled.append(openTag).append(body).append(closeTag);
            log.info("Вспомнилось (близость {}): {}", String.format("%.3f", match.relatedness()),
                    entry.body().lines().findFirst().orElse("").strip());
        }
        return recalled.toString();
    }

    /**
     * Запрос к памяти строится и по рассуждениям тоже, а не только по сказанному:
     * то, о чём она сейчас думает, точнее задаёт, что стоит вспомнить.
     * <p>
     * Длина ограничена, и обрезается начало: у модели эмбеддингов свой предел,
     * а одно подробное описание фото или видео способно занять его целиком —
     * тогда вектор не считается вовсе и не вспоминается ничего. Ближе к концу
     * лежит то, о чём говорят прямо сейчас, поэтому хвост и оставляем.
     */
    static String topicOf(List<Message> context) {
        StringBuilder topic = new StringBuilder();
        for (Message message : context.subList(Math.max(0, context.size() - CONTEXT_DEPTH), context.size())) {
            append(topic, message.reasoningContent());
            append(topic, message.content());
        }
        if (topic.length() <= MAX_TOPIC_CHARS) {
            return topic.toString();
        }
        int cut = topic.length() - MAX_TOPIC_CHARS;
        // не оставляем полсимвола эмодзи: непарный суррогат портит запрос
        if (Character.isLowSurrogate(topic.charAt(cut))) {
            cut++;
        }
        return topic.substring(cut);
    }

    private static void append(StringBuilder topic, String text) {
        if (text != null && !text.isBlank()) {
            topic.append(text).append("\n\n---\n\n");
        }
    }

    /** Разговор начался заново — прежние воспоминания снова можно вспомнить. */
    public void forget() {
        threshold = 0.5;
        injected.clear();
    }
}
