package ru.rainedev.raine.core;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import ru.rainedev.raine.llm.LlmFailure;
import ru.rainedev.raine.memory.PendingConversations;

/** Необработанные уведомления хранятся на диске до подтверждения циклом. */
public final class NotificationRecovery {
    private final PendingConversations disk;
    private final LifeLoop loop;
    private final LinkedHashMap<Path, Long> waiting = new LinkedHashMap<>();
    // Порядок событий внутри процесса. Пакеты с диска могут отставать от живой
    // очереди на несколько моментов, когда там уже нет свежего превью для сравнения.
    private final Map<String, Long> latestLive = new HashMap<>();
    private long sequence;

    public NotificationRecovery(PendingConversations disk, LifeLoop loop) {
        this.disk = disk;
        this.loop = loop;
        for (Path file : disk.waitingFailures()) waiting.put(file, 0L);
    }

    public boolean failed(Notification notice, RuntimeException cause) {
        Path file = notice.pendingFile();
        if (file == null) {
            file = disk.keepFailure(notice.text(), loop.context(), String.valueOf(cause.getMessage()),
                    notice.ownText(), notice.impulse(), notice.reminder());
        }
        // Невалидный запрос или отказ по содержимому не должен отравлять каждый
        // следующий момент. Для временного сбоя достаточно паузы самого цикла.
        if (cause instanceof UncheckedIOException || cause instanceof LifeLoop.UnseenNotification
                || cause instanceof LlmFailure failure && (failure.retryable() || failure.requiresOperator())) {
            synchronized (waiting) {
                waiting.putIfAbsent(file, ++sequence);
            }
            return true;
        }
        return false;
    }

    void submitted(String tag) {
        synchronized (waiting) {
            if (!waiting.isEmpty()) latestLive.put(tag, ++sequence);
        }
    }

    boolean superseded(Path file, String tag) {
        synchronized (waiting) {
            return latestLive.getOrDefault(tag, 0L) > waiting.getOrDefault(file, Long.MAX_VALUE);
        }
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
                file = waiting.firstEntry().getKey();
            }
            var restored = disk.readFailure(file);
            if (restored.isPresent()) {
                var notice = restored.get();
                if (notice.notification().isBlank()) {
                    disk.done(file);
                } else if (!loop.trySubmit(new Notification(notice.notification(), new Toolbox(),
                        notice.ownText(), notice.impulse(), file, notice.reminder()))) {
                    return;
                }
            }
            // Битый файл оставляем на диске для разбора, пропускаем в этой сессии.
            synchronized (waiting) {
                waiting.remove(file);
                if (waiting.isEmpty()) latestLive.clear();
            }
        }
    }
}
