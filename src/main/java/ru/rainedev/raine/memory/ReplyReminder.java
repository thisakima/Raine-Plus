package ru.rainedev.raine.memory;

/** Ссылка на конкретное напоминание. В том же чате уже может быть новое обещание. */
public record ReplyReminder(Kind kind, long chatId, long atMillis) {
    public enum Kind { DEFERRED, UNANSWERED }

    public ReplyReminder {
        java.util.Objects.requireNonNull(kind);
    }

    public boolean current(DeferredReplies deferred, PendingReplies pending) {
        return switch (kind) {
            case DEFERRED -> deferred.isCurrent(chatId, atMillis);
            case UNANSWERED -> pending.isCurrent(chatId, atMillis);
        };
    }
}
