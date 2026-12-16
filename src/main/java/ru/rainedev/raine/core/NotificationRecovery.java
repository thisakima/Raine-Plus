package ru.rainedev.raine.core;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import ru.rainedev.raine.llm.LlmFailure;
import ru.rainedev.raine.memory.PendingConversations;

/** Необработанные уведомления хранятся на диске до подтверждения циклом. */
public final class NotificationRecovery {
    private final PendingConversations disk;
    private final LifeLoop loop;
    private final LinkedHashSet<Path> waiting;

    public NotificationRecovery(PendingConversations disk, LifeLoop loop) {
        this.disk = disk;
        this.loop = loop;
        this.waiting = new LinkedHashSet<>(disk.waitingFailures());
    }

    public boolean failed(Notification notice, RuntimeException cause) {
        Path file = notice.pendingFile();
        if (file == null) {
            file = disk.keepFailure(notice.text(), loop.context(), String.valueOf(cause.getMessage()),
                    notice.ownText(), notice.impulse());
        }
        // Невалидный запрос или отказ по содержимому не должен отравлять каждый
        // следующий момент. Для временного сбоя достаточно паузы самого цикла.
        if (cause instanceof UncheckedIOException || cause instanceof LifeLoop.QueueFull
                || cause instanceof LlmFailure failure && (failure.retryable() || failure.requiresOperator())) {
            synchronized (waiting) {
                waiting.add(file);
            }
            return true;
        }
        return false;
    }

    public boolean hasWaiting() {
        synchronized (waiting) {
            return !waiting.isEmpty();
        }
    }

    /** Единственный потребитель — поток жизни. Не держим монитор при чтении с диска. */
    public void replay() {
        // Ограничиваем размер пачки, чтобы старый хвост не занял весь контекст.
        for (int i = 0; i < 20; i++) {
            Path file;
            synchronized (waiting) {
                if (waiting.isEmpty()) return;
                file = waiting.getFirst();
            }
            var restored = disk.readFailure(file);
            if (restored.isPresent()) {
                var notice = restored.get();
                if (notice.notification().isBlank()) {
                    disk.done(file);
                } else if (!loop.trySubmit(new Notification(notice.notification(), new Toolbox(),
                        notice.ownText(), notice.impulse(), file))) {
                    return;
                }
            }
            // Битый файл оставляем на диске для разбора, пропускаем в этой сессии.
            synchronized (waiting) {
                waiting.remove(file);
            }
        }
    }
}
