package ru.rainedev.raine.phone;

import java.util.random.RandomGenerator;

/**
 * Опечатки от усталости и неудобной клавиатуры.
 * <p>
 * Живой человек, печатая с телефона под партой или полусонный в час ночи,
 * промахивается пальцем: меняет две буквы местами, задваивает, пропускает.
 * Без этого даже с задержками её текст выходит подозрительно безупречным —
 * и это первое, что выдаёт машину в переписке.
 * <p>
 * Это имитация руки, а не правка смысла: меняется одна буква в одном слове,
 * не чаще одного раза на сообщение. Ссылки, юзернеймы, числа, эмодзи и
 * служебные токены не трогаются — там опечатка была бы не человеческой
 * небрежностью, а поломкой.
 * <p>
 * Что именно происходит с буквой — берётся из {@link Keyboard}: чаще всего
 * палец бьёт по соседнему ключу, реже задваивает или проскакивает. Частоту
 * решает вызывающий (на ходу и ночью чаще, за ноутбуком почти никогда), а
 * не этот класс: тут только форма промаха.
 */
public final class Typos {

    /** Длиннее этого сообщение уже не «одной рукой на ходу». */
    private static final int MAX_TOUCHED_WORD = 12;

    private Typos() {}

    /**
     * @param text  что она хотела написать
     * @param rate  вероятность опечатки на сообщение (0..1)
     * @return текст, возможно, с одной опечаткой
     */
    public static String maybe(String text, double rate, RandomGenerator random) {
        // Внутри фрагмента кода отдельное слово между пробелами тоже часть точного текста.
        if (text == null || text.isBlank() || rate <= 0 || text.indexOf('`') >= 0) {
            return text;
        }
        if (random.nextDouble() >= Math.clamp(rate, 0, 1)) {
            return text;
        }
        // ищем слова, которые можно безопасно испортить
        int[] candidates = wordStarts(text);
        if (candidates.length == 0) {
            return text;
        }
        int start = candidates[random.nextInt(candidates.length)];
        int end = wordEnd(text, start);
        if (end - start < 4) {
            return text;
        }
        // Промах пальца по соседней клавише — самая частая настоящая опечатка,
        // поэтому идёт первой по весу. Остальные три — то, что случается, когда
        // палец не попал, а задел: задвоил, проскочил, поменял местами.
        // Раньше здесь был ровный случайный выбор, и «опечатка» выходила такой,
        // какой её не делает ни одна рука.
        int roll = random.nextInt(10);
        if (roll < 6) {
            String slipped = neighbourKey(text, start, end, random);
            if (slipped != null) {
                return slipped;
            }
            // в слове нет букв с соседями (цифры, латиница вне карты) —
            // падаем на обычные способы
        }
        return switch (random.nextInt(3)) {
            case 0 -> swap(text, start, end, random);
            case 1 -> duplicate(text, start, end, random);
            default -> drop(text, start, end, random);
        };
    }

    /**
     * Замена буквы на соседнюю по клавиатуре — промах большого пальца.
     * <p>
     * Возвращает null, если в слове не нашлось буквы, у которой вообще есть
     * соседи: тогда вызывающий берёт другой вид опечатки.
     */
    private static String neighbourKey(String text, int start, int end, RandomGenerator random) {
        java.util.List<Integer> usable = new java.util.ArrayList<>(end - start);
        for (int at = start; at < end; at++) {
            if (!Keyboard.neighbours(text.charAt(at)).isEmpty()) {
                usable.add(at);
            }
        }
        if (usable.isEmpty()) {
            return null;
        }
        int at = usable.get(random.nextInt(usable.size()));
        java.util.List<Character> options = Keyboard.neighbours(text.charAt(at));
        char hit = options.get(random.nextInt(options.size()));
        // регистр сохраняется: промах не делает букву заглавной
        if (Character.isUpperCase(text.charAt(at))) {
            hit = Character.toUpperCase(hit);
        }
        return text.substring(0, at) + hit + text.substring(at + 1);
    }

    /** Меняет две соседние буквы местами: «привет» → «привте». */
    private static String swap(String text, int start, int end, RandomGenerator random) {
        int at = start + random.nextInt(end - start - 1);
        return text.substring(0, at) + text.charAt(at + 1) + text.charAt(at) + text.substring(at + 2);
    }

    /** Задваивает букву: «норм» → «ноорм». */
    private static String duplicate(String text, int start, int end, RandomGenerator random) {
        int at = start + random.nextInt(end - start);
        char letter = text.charAt(at);
        return text.substring(0, at) + letter + text.substring(at);
    }

    /** Пропускает букву: «сейчас» → «сйчас». */
    private static String drop(String text, int start, int end, RandomGenerator random) {
        int at = start + random.nextInt(end - start);
        return text.substring(0, at) + text.substring(at + 1);
    }

    /** Начала слов, которые можно трогать. */
    private static int[] wordStarts(String text) {
        java.util.List<Integer> starts = new java.util.ArrayList<>();
        // по токенам: слово, внутри которого есть : / @ # . или цифры —
        // это ссылка, ник или число, а не текст пальцем; его не трогаем
        int i = 0;
        while (i < text.length()) {
            while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            int start = i;
            while (i < text.length() && !Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            int end = i;
            if (end <= start) {
                continue;
            }
            String token = text.substring(start, end);
            if (!isPlainWord(token)) {
                continue;
            }
            if (token.length() >= 4 && token.length() <= MAX_TOUCHED_WORD) {
                starts.add(start);
            }
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    /** Токен — обычное слово: только буквы (кириллица/латиница), без знаков. */
    private static boolean isPlainWord(String token) {
        if (token.isEmpty()) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!isLetter(c)) {
                return false;
            }
        }
        return true;
    }

    private static int wordEnd(String text, int start) {
        int end = start;
        while (end < text.length() && isLetter(text.charAt(end))) {
            end++;
        }
        return end;
    }

    /** Кириллица и латиница без диакритики: остальное — не «печать пальцем». */
    private static boolean isLetter(char c) {
        return Character.isLetter(c) && c < 0x2000;
    }
}
