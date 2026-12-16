package ru.rainedev.raine.core;

import java.nio.file.Path;
import ru.rainedev.raine.memory.ReplyReminder;

/**
 * Событие, требующее внимания: сообщение, напоминание, повод подумать.
 *
 * @param text    что Raine увидит
 * @param tools   действия, доступные немедленно — например, открыть чат
 * @param ownText текст говорит то, чего в переписке не прочесть: снимок готов,
 *                файл называется так-то. Открытый чат такой текст не заменяет,
 *                а встаёт под ним — иначе сказанное пропадёт, не дойдя до неё
 * @param impulse порыв: она сама решила что-то сделать, а не ей написали.
 *                Пока Telegram недоступен, жить можно только с ними
 * @param pendingFile исходный файл восстановленного уведомления
 * @param reminder какое ожидание нужно сверить перед показом
 */
public record Notification(String text, Toolbox tools, boolean ownText, boolean impulse, Path pendingFile,
                           ReplyReminder reminder) {

    public Notification(String text, Toolbox tools, boolean ownText, boolean impulse, Path pendingFile) {
        this(text, tools, ownText, impulse, pendingFile, null);
    }

    public static Notification reminder(String text, ReplyReminder reminder) {
        return new Notification(text, new Toolbox(), true, false, null, reminder);
    }

    public Notification {
        // уведомление без набора инструментов роняло бы ход на tools().all()
        tools = tools == null ? new Toolbox() : tools;
    }

    public Notification(String text, Toolbox tools, boolean ownText, boolean impulse) {
        this(text, tools, ownText, impulse, null);
    }

    public Notification(String text, Toolbox tools, boolean ownText) {
        this(text, tools, ownText, false);
    }

    public Notification(String text, Toolbox tools) {
        this(text, tools, false, false);
    }

    public Notification(String text) {
        this(text, new Toolbox(), false, false);
    }

    /** Тот же повод, но помеченный как её собственный порыв. */
    public Notification asImpulse() {
        return new Notification(text, tools, ownText, true, pendingFile, reminder);
    }
}
