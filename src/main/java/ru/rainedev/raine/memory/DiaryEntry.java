package ru.rainedev.raine.memory;

/**
 * Запись дневника — единица долгой памяти.
 *
 * @param id         он же имя файла: unix-время создания
 * @param body       текст записи, как его читает модель
 * @param embedding  вектор для поиска по смыслу
 * @param metadata   опыт использования записи
 */
public record DiaryEntry(String id, String body, double[] embedding, Metadata metadata) {

    /**
     * @param score      накопленная полезность: растёт, когда запись оказывается к месту
     * @param confidence 1 означает факт, а не домысел — такие записи не переписываются
     * @param lastUsed   когда последний раз попадала в контекст
     * @param usageCount сколько раз пригодилась
     */
    public record Metadata(double score, double confidence, String lastUsed, int usageCount) {

        public static Metadata fresh() {
            return new Metadata(0, 0, "never", 0);
        }

        /** Запись пригодилась: чем выше близость, тем заметнее прибавка.
         *  Слабое совпадение («вспомнили не в тему») снижает оценку — это
         *  намеренно. После разделения близости и тускнения сюда приходит
         *  чистая близость, поэтому точное совпадение всегда даёт прибавку. */
        public Metadata used(double relatedness, String now) {
            return new Metadata(score + (relatedness - 0.5) * 2, confidence, now, usageCount + 1);
        }
    }

    public DiaryEntry withMetadata(Metadata updated) {
        return new DiaryEntry(id, body, embedding, updated);
    }

    /**
     * Сравнение id по времени, а не по строке. Id — время в секундах, и
     * строчное сравнение верно только пока у всех записей одинаковая длина:
     * у рукотворных id («7») и на смене разрядности (999999999 → 1000000000)
     * оно ставит свежее выше старого. Сначала пробуем число, строкой —
     * только если id не числовой.
     */
    public static int compareIds(String left, String right) {
        Long a = parseId(left);
        Long b = parseId(right);
        if (a != null && b != null) {
            return Long.compare(a, b);
        }
        // Числовые id — раньше нечисловых: иначе смешанное сравнение
        // («2» < «10» числом, «10» < «1x» строкой, «1x» < «2» строкой)
        // нарушало транзитивность, и TimSort падал с «Comparison method
        // violates its general contract» на списке от 32 записей.
        if (a != null) return -1;
        if (b != null) return 1;
        return left.compareTo(right);
    }

    private static Long parseId(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException notNumeric) {
            return null;
        }
    }
}
