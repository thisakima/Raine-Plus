package ru.rainedev.raine.memory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

/**
 * Средняя память — то, что человек держит в голове день-три: обещания,
 * незакрытые дела, настроение и самочувствие.
 * <p>
 * Дневник помнит события, но не помнит, что она обещала перезвонить и что
 * весь день сегодня раздражена. Эта часть дописывается в системный промпт
 * и потому влияет на тон каждого ответа.
 */
public final class WorkingMemory {

    private static final Logger log = LoggerFactory.getLogger(WorkingMemory.class);

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru"));

    private static final int MAX_ATTEMPTS = 3;

    private final Path file;
    private final LlmClient llm;
    private final String characterName;

    public WorkingMemory(Path file, LlmClient llm, String characterName) {
        this.file = file;
        this.llm = llm;
        this.characterName = characterName;
    }

    /**
     * Файл чистится и при чтении тоже, а не только при записи: его правят руками,
     * переносят с прежней машины, а иногда там оседает разметка чужой модели —
     * и всё это уходит прямо в системный промпт, где ему совсем не место.
     */
    public String read() {
        try {
            return readNotes();
        } catch (IOException e) {
            log.warn("Не удалось прочитать рабочую память: {}", e.getMessage());
            return "";
        }
    }

    private String readNotes() throws IOException {
        if (Files.notExists(file)) return "";
        return ModelText.unwrap(Files.readString(file), "things_to_remember");
    }

    /**
     * Дополнение к системному промпту. Состояние тела и настроения задаёт тон
     * ответов — поэтому оно и попадает в промпт, а не в обычное сообщение.
     */
    public String asPromptSuffix() {
        String remembered = read();
        if (remembered.isEmpty()) {
            return "";
        }
        return """
                <things_to_remember>
                %s
                </things_to_remember>
                Let the "physical state" and "emotional state" from these notes color what you write.
                """.formatted(remembered);
    }

    /** Пересобирает память по свежему разговору, сохраняя незакрытые дела. */
    public boolean update(String systemPrompt, List<Message> context) {
        return update(systemPrompt, context, false);
    }

    boolean updateForRecovery(String systemPrompt, List<Message> context) {
        return update(systemPrompt, context, true);
    }

    private synchronized boolean update(String systemPrompt, List<Message> context, boolean propagateFailure) {
        if (context.isEmpty()) {
            return true;
        }
        List<Message> conversation = new ArrayList<>(context);
        String original;
        try {
            original = readNotes();
            conversation.add(Message.user(buildPrompt(original)));
        } catch (IOException e) {
            // Нельзя перезаписывать заметки, если модель не видела предыдущую версию.
            if (propagateFailure) throw new UncheckedIOException(e);
            log.warn("Рабочая память недоступна для обновления: {}", e.getMessage());
            return false;
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String content;
            try {
                var response = llm.chat(systemPrompt, conversation, null);
                if (ModelText.invalidMemoryReply(response)) return false;
                if (response.truncated()) {
                    log.warn("Рабочая память обрезана по длине, попытка {} из {}", attempt, MAX_ATTEMPTS);
                    conversation.add(Message.user("Your reply was cut off. Write a shorter things_to_remember."));
                    continue;
                }
                content = response.text();
            } catch (RuntimeException e) {
                if (propagateFailure) throw e;
                log.warn("Не удалось обновить рабочую память: {}", e.getMessage());
                return false;
            }
            // content бывает null (обрезанный ответ, reasoning без текста):
            // looksLikeToolCall это переживает, но unwrap(null) вернул бы
            // пустую строку — и мы молча теряли бы попытку, а не чинили
            if (content == null) {
                content = "";
            }
            if (ModelText.looksLikeToolCall(content)) {
                log.warn("В рабочей памяти оказалась разметка вызова, попытка {} из {}", attempt, MAX_ATTEMPTS);
                conversation.add(Message.user("Do not write tool calls. Answer with plain text only."));
                continue;
            }
            String cleaned = ModelText.unwrap(content, "things_to_remember");
            if (cleaned.isBlank()) {
                // пустой ответ (в т.ч. null→"") не должен выглядеть как
                // «модель промолчала» без подсказки: без неё следующий запрос
                // уходит с тем же пустым assistant-сообщением
                conversation.add(Message.user("Your last reply was empty. Write the updated "
                        + "things_to_remember as plain text only, briefly, preserving unfinished tasks."));
                continue;
            }
            // Ответ мог занять минуты. Если заметки за это время поправили
            // вручную, пересобираем их с новой версией в том же бюджете попыток.
            try {
                String current = readNotes();
                if (!current.equals(original)) {
                    original = current;
                    conversation = new ArrayList<>(context);
                    conversation.add(Message.user(buildPrompt(current)));
                    continue;
                }
            } catch (IOException e) {
                if (propagateFailure) throw new UncheckedIOException(e);
                log.warn("Не удалось сверить заметки перед сохранением: {}", e.getMessage());
                return false;
            }
            write(cleaned);
            return true;
        }
        log.warn("Рабочая память не обновлена — оставляю прежнюю");
        return false;
    }

    private void write(String content) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            ru.rainedev.raine.storage.AtomicFiles.writeString(file, content + "\n");
            log.info("Рабочая память обновлена, {} символов", content.length());
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось сохранить рабочую память", e);
        }
    }

    private String buildPrompt(String previous) {
        LocalDate today = LocalDate.now();
        StringBuilder prompt = new StringBuilder("""
                Update the notes for %s to %s. Use the supplied exchanges and earlier notes as sources.
                Return the updated notes directly as text.
                """.formatted(DATE.format(today.minusDays(3)), DATE.format(today)));

        if (!previous.isEmpty()) {
            prompt.append("""

                    <previous_things_to_remember>
                    %s
                    </previous_things_to_remember>
                    The new notes replace these. Carry forward commitments and reminders that are still open.
                    Use later evidence to update or close them. Let stale context go when it has stopped mattering.
                    Current clothes and accessories are stored separately.
                    """.formatted(previous));
        }

        prompt.append("""

                Keep open promises, reminders, unfinished plans and facts that matter to an ongoing exchange.
                Add %s's emotional or physical state when the source establishes it and it still matters.
                A notification, a draft or a tool suggestion does not make an action a fact.

                Write only as much as there is to remember, up to 500 words. Keep the date of the last update
                with each item when the date is known. Write the notes as plain text.
                """.formatted(characterName));

        return prompt.toString();
    }
}
