package ru.rainedev.raine.phone;

import it.tdlight.jni.TdApi;

/**
 * Описывает вложение словами. Отдельный интерфейс, потому что разметка
 * сообщений — чистое преобразование, а разглядывание картинки и распознавание
 * голоса ходят в сеть.
 */
@FunctionalInterface
public interface MediaDescriber {

    /** @return описание для подстановки под вложение или пустая строка */
    String describe(TdApi.Message message);

    /**
     * Картинки уходят в разговор байтами, а не текстовым описанием.
     * Нужен ChatScreen: предварительный разбор (MediaAhead) в этом режиме —
     * двойная работа, его результат потом выбрасывается.
     */
    default boolean nativeVision() {
        return false;
    }

    /**
     * У нативного видео кадры уходят байтами, но звук — нет: его расшифровка
     * должна остаться текстом. Для таких сообщений описание не подавляется.
     */
    default boolean videoNeedsText(TdApi.Message message) {
        return false;
    }

    /**
     * Нужно ли прогревать описание этого сообщения заранее. При нативном
     * зрении фото/стикеры уходят картинкой и текстового описания не требуют,
     * а голосовые, кружки и звук видео — требуют, и разбирать их по очереди
     * в рендере слишком долго.
     */
    default boolean needsTextWarmup(TdApi.Message message) {
        return true;
    }


    /** Восприятие не подключено: видно только тип вложения. */
    MediaDescriber NONE = message -> "";
}
