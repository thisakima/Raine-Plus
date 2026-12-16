package ru.rainedev.raine.memory;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

/**
 * Переносит разговор в долгую память: просит модель пересказать его записями
 * и сохраняет то, чего в дневнике ещё нет.
 */
public final class DiaryWriter {

    private static final Logger log = LoggerFactory.getLogger(DiaryWriter.class);

    /** Разделитель между записями в ответе модели. */
    private static final String SEPARATOR = "---";

    /** Короче этого — обрывок, а не воспоминание. */
    private static final int MIN_ENTRY_LENGTH = 20;

    private static final int MAX_ATTEMPTS = 3;

    /** Порог повтора: внутренняя константа, конфигом больше не задаётся. */
    public static final double PLAGIARISM_THRESHOLD = 0.97;

    private final Diary diary;
    private final LlmClient llm;
    private final java.util.function.Supplier<String> savePrompt;
    private final double plagiarismThreshold;

    public DiaryWriter(Diary diary, LlmClient llm, String savePrompt) {
        this(diary, llm, () -> savePrompt, PLAGIARISM_THRESHOLD);
    }

    public DiaryWriter(Diary diary, LlmClient llm, java.util.function.Supplier<String> savePrompt) {
        this(diary, llm, savePrompt, PLAGIARISM_THRESHOLD);
    }

    /** Совместимость с тестами: явный порог. */
    public DiaryWriter(Diary diary, LlmClient llm, String savePrompt, double plagiarismThreshold) {
        this(diary, llm, () -> savePrompt, plagiarismThreshold);
    }

    /** Совместимость с тестами: явный порог. */
    public DiaryWriter(Diary diary, LlmClient llm, java.util.function.Supplier<String> savePrompt,
                       double plagiarismThreshold) {
        this.diary = diary;
        this.llm = llm;
        this.savePrompt = savePrompt;
        this.plagiarismThreshold = plagiarismThreshold;
    }

    /** @return сохранённые записи; пусто, если сохранять оказалось нечего */
    public List<DiaryEntry> save(String systemPrompt, List<Message> context) {
        return save(systemPrompt, context, false);
    }

    /** A failed summary must leave the original conversation available for another attempt. */
    public List<DiaryEntry> saveStrict(String systemPrompt, List<Message> context) {
        return save(systemPrompt, context, true);
    }

    private List<DiaryEntry> save(String systemPrompt, List<Message> context, boolean strict) {
        if (context.isEmpty()) {
            return List.of();
        }

        String summary = askForSummary(systemPrompt, context);
        if (summary.isBlank()) {
            log.warn("Пересказ разговора не получен — записи не сохранены");
            if (strict) throw new IllegalStateException("Пересказ не получен, исходный разговор нужно сохранить");
            return List.of();
        }
        if (strict && Arrays.stream(summary.replace("- --", SEPARATOR).replace("-- -", SEPARATOR)
                .split("(?m)^\\s*---\\s*$")).noneMatch(part -> part.strip().length() >= MIN_ENTRY_LENGTH)) {
            throw new IllegalStateException("Пересказ слишком короткий, исходный разговор нужно сохранить");
        }
        List<DiaryEntry> saved = persist(summary, strict);
        // Пусто после persist в строгом режиме означает только одно: все
        // куски оказались повторами уже лежащих в дневнике записей (ошибки
        // эмбеддинга/записи бросают выше, короткий пересказ отсечён выше).
        // Это не потеря разговора, а успех: падать здесь значило бы держать
        // safety-файл первым в pending и блокировать все следующие очереди
        // при каждом запуске.
        if (strict && saved.isEmpty()) {
            log.info("Пересказ целиком уже есть в дневнике — повтор не сохраняю");
        }
        return saved;
    }

    private String askForSummary(String systemPrompt, List<Message> context) {
        List<Message> conversation = new ArrayList<>(context);
        conversation.add(Message.user(savePrompt.get()));

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            ChatResponse response = llm.chat(systemPrompt, conversation, null);
            if (ModelText.invalidMemoryReply(response)) return "";
            if (response.truncated()) {
                // Обрезанный пересказ — половина разговора; сохранять его и
                // удалять исходник нельзя. Просим короче и пробуем снова.
                log.warn("Пересказ обрезан по длине, попытка {} из {}", attempt, MAX_ATTEMPTS);
                conversation.add(Message.user("The summary was cut off. Write a shorter summary."));
                continue;
            }
            String content = response.text() == null ? "" : response.text().strip();

            if (content.isBlank()) {
                // модель попыталась действовать инструментом, хотя их здесь нет
                conversation.add(Message.user("Tools are not available; write the summary without tools."));
                continue;
            }
            if (ModelText.looksLikeToolCall(content)) {
                log.warn("Модель написала вызов инструмента текстом, попытка {} из {}", attempt, MAX_ATTEMPTS);
                conversation.add(Message.user(
                        "Do not write tool calls. Answer with plain text only: the diary entries themselves."));
                continue;
            }
            return content;
        }
        return "";
    }

    private List<DiaryEntry> persist(String summary, boolean strict) {
        // модель порой ставит разделитель с лишними пробелами
        // разделитель — строка целиком «---», а не любое вхождение: запись
        // с markdown-разделителем внутри разваливалась бы на обрывки
        String normalized = summary.replace("- --", SEPARATOR).replace("-- -", SEPARATOR);

        // Сначала считаем и проверяем ВСЕ векторы, потом пишем: иначе сбой
        // эмбеддинга на второй части оставлял первую записанной, а сообщение
        // говорило «весь пересказ не сохранён», и pending пересказывался заново
        List<String> parts = new ArrayList<>();
        List<double[]> vectors = new ArrayList<>();
        for (String part : Arrays.stream(normalized.split("(?m)^\\s*---\\s*$")).map(String::strip).toList()) {
            if (part.length() < MIN_ENTRY_LENGTH) {
                // обрывок — не теряем молча: в строгом режиме это потеря разговора
                if (strict && !part.isEmpty()) {
                    log.warn("Пересказ: короткий кусок отброшен ({} символов): {}",
                            part.length(), part.lines().findFirst().orElse(""));
                }
                continue;
            }
            double[] embedding;
            try {
                embedding = llm.embedding(part);
            } catch (RuntimeException e) {
                throw new IllegalStateException("Не удалось сохранить весь пересказ: ошибка эмбеддинга", e);
            }
            if (embedding == null || embedding.length == 0 || !Similarity.finite(embedding)) {
                throw new IllegalStateException("Не удалось сохранить весь пересказ: вектор пуст или нечисловой");
            }
            parts.add(part);
            vectors.add(embedding);
        }
        List<DiaryEntry> saved = new ArrayList<>();
        // Восстановление pending и текущий разговор могут сохраняться
        // одновременно. Проверка повторов и запись используют один снимок дневника.
        synchronized (diary) {
            try {
                for (int i = 0; i < parts.size(); i++) {
                    if (isPlagiarism(vectors.get(i), parts.get(i))) {
                        continue;
                    }
                    saved.add(diary.save(parts.get(i), vectors.get(i)));
                }
            } catch (RuntimeException failure) {
                // Запись упала посередине. Убираем сохранённые части перед
                // повторным пересказом из pending.
                for (DiaryEntry entry : saved) {
                    try {
                        Files.deleteIfExists(diary.directory().resolve(entry.id() + ".md"));
                    } catch (IOException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                diary.reload();
                throw failure;
            }
        }
        log.info("В дневник добавлено записей: {}", saved.size());
        return saved;
    }

    /** То же самое, но другими словами, память не обогащает — только раздувает. */
    private boolean isPlagiarism(double[] embedding, String part) {
        // queryAll: записи, уже поднятые в разговор через take, из обычной
        // выдачи скрыты — а их пересказ как раз сюда и приходит
        List<Diary.Match> matches = diary.queryAll(embedding);
        if (matches.isEmpty()) {
            return false;
        }
        Diary.Match closest = matches.getFirst();
        if (closest.relatedness() > plagiarismThreshold) {
            log.info("Уже записано (близость {}), пропускаю: {}",
                    String.format("%.3f", closest.relatedness()), part.lines().findFirst().orElse("").strip());
            return true;
        }
        return false;
    }
}
