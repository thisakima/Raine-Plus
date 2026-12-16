package ru.rainedev.raine.memory;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.LlmFailure;
import ru.rainedev.raine.llm.Message;

/** Сохраняет разговор в два этапа. Файл остаётся страховкой до завершения обоих. */
public final class ConversationRecovery implements Runnable {
    private static final Logger log = LoggerFactory.getLogger(ConversationRecovery.class);
    private enum Result { SAVED, RETRY, RETAINED }
    private record Job(Path file, boolean notesSaved) {}
    private final ConcurrentLinkedQueue<Job> queue = new ConcurrentLinkedQueue<>();
    private final PendingConversations disk;
    private final WorkingMemory notes;
    private final DiaryWriter writer;
    private final String notesPrompt;
    private final String diaryPrompt;

    public ConversationRecovery(PendingConversations disk, WorkingMemory notes, DiaryWriter writer,
                                String notesPrompt, String diaryPrompt) {
        this.disk = disk;
        this.notes = notes;
        this.writer = writer;
        this.notesPrompt = notesPrompt;
        this.diaryPrompt = diaryPrompt;
        // Единственный обход каталога до запуска цикла. Страховочные копии
        // незавершённых живых запросов не должны попасть в фоновую очередь.
        for (Path file : disk.waiting()) queue.add(new Job(file, false));
    }

    /** Если не удались ни запись на диск, ни пересказ, вызывающий возвращает контекст в память. */
    public boolean save(List<Message> conversation) {
        if (conversation.isEmpty()) return true;
        return store(new Job(disk.keep(conversation), false), conversation) == Result.SAVED;
    }

    private Result store(Job job, List<Message> conversation) {
        boolean notesSaved = job.notesSaved();
        try {
            if (!notesSaved) {
                if (!notes.updateForRecovery(notesPrompt, conversation)) {
                    throw new IllegalStateException("Рабочая память не обновлена");
                }
                notesSaved = true;
            }
            writer.saveStrict(diaryPrompt, conversation);
            disk.done(job.file());
            return Result.SAVED;
        } catch (RuntimeException error) {
            if (job.file() == null) throw error;
            log.warn("Разговор {} оставлен в pending: {}", job.file().getFileName(), error.getMessage());
            // Отказ именно на этот текст или негодный пересказ не должны
            // останавливать очередь остальных разговоров или зациклить запрос.
            if (!temporary(error)) return Result.RETAINED;
            queue.add(new Job(job.file(), notesSaved));
            return Result.RETRY;
        }
    }

    private static boolean temporary(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof UncheckedIOException) return true;
            if (cause instanceof LlmFailure failure) return failure.retryable() || failure.requiresOperator();
        }
        return false;
    }

    /** Один потребитель. После сетевого сбоя даём провайдеру восстановиться. */
    void retryBatch() {
        for (int i = queue.size(); i > 0 && !Thread.currentThread().isInterrupted(); i--) {
            Job job = queue.poll();
            if (job == null) return;
            var conversation = disk.read(job.file());
            if (conversation.isEmpty()) {
                log.warn("Отложенный разговор {} пуст или повреждён — оставляю для проверки", job.file().getFileName());
                continue;
            }
            if (store(job, conversation) == Result.RETRY) return;
        }
    }

    @Override public void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                retryBatch();
                Thread.sleep(Duration.ofMinutes(5));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
