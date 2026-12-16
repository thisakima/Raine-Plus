package ru.rainedev.raine.phone;

/**
 * Телефонная клавиатура: где какая буква и какие клавиши соседние.
 * <p>
 * Промах пальца — это не случайная буква вместо нужной. Большой палец бьёт
 * по соседнему ключу: «привет» превращается в «привет» через «р»→«е» или
 * «т»→«ь», а не в «пзивет». Без карты соседей «опечатка» выходила такой,
 * какой её не делает ни одна рука, и читалась ровно как машинный шум.
 * <p>
 * Раскладка — та, на которой печатает большинство русскоязычных телефонов:
 * ЙЦУКЕН, три ряда со сдвигом. Сдвиг важен: на настоящей клавиатуре ряды
 * смещены друг относительно друга, поэтому сосед сверху — не тот же индекс,
 * а соседний по горизонтали.
 * <p>
 * Латинские буквы тоже есть: она иногда печатает по-английски, и промах
 * там такой же промах.
 */
public final class Keyboard {

    /**
     * Ряды русской раскладки, как на экране телефона.
     * <p>
     * «ё» в нижнем ряду нет намеренно: она живёт под долгим нажатием «е»,
     * и в тексте её всё равно не бывает (см. стиль-гайд).
     */
    private static final String[] RU_ROWS = {
            "йцукенгшщзхъ",
            "фывапролджэ",
            "ячсмитьбю",
    };

    private static final String[] EN_ROWS = {
            "qwertyuiop",
            "asdfghjkl",
            "zxcvbnm",
    };

    /**
     * Горизонтальный сдвиг ряда в долях клавиши.
     * <p>
     * На настоящей клавиатуре верхний ряд начинается левее нижнего: «q» стоит
     * над левым краем «a» с зазором в полклавиши. Без этого сосед сверху
     * определялся бы по одному индексу, и «промах вверх» уезжал бы на букву,
     * до которой палец физически не дотягивается.
     */
    private static final double[] RU_OFFSETS = {0.0, 0.5, 1.0};
    private static final double[] EN_OFFSETS = {0.0, 0.25, 0.75};

    /** Дальше этого ключи уже не соседи: палец столько не промахивается. */
    private static final double NEIGHBOUR_REACH = 1.35;

    private Keyboard() {}

    /**
     * Соседние клавиши для буквы — те, куда реально может попасть палец.
     *
     * @return буквы-соседи; пусто, если символ не буква или не на клавиатуре
     */
    public static java.util.List<Character> neighbours(char letter) {
        char lower = Character.toLowerCase(letter);
        for (String[] rows : new String[][] {RU_ROWS, EN_ROWS}) {
            double[] offsets = rows == RU_ROWS ? RU_OFFSETS : EN_OFFSETS;
            for (int row = 0; row < rows.length; row++) {
                int index = rows[row].indexOf(lower);
                if (index < 0) {
                    continue;
                }
                return near(rows, offsets, row, index);
            }
        }
        return java.util.List.of();
    }

    /** Все ключи, чей центр ближе {@link #NEIGHBOUR_REACH} к нашему. */
    private static java.util.List<Character> near(String[] rows, double[] offsets, int row, int index) {
        java.util.List<Character> out = new java.util.ArrayList<>(6);
        double mine = index + offsets[row];
        for (int other = 0; other < rows.length; other++) {
            String line = rows[other];
            for (int at = 0; at < line.length(); at++) {
                if (other == row && at == index) {
                    continue;
                }
                double distance = Math.hypot(at + offsets[other] - mine, (other - row) * 0.9);
                if (distance <= NEIGHBOUR_REACH) {
                    out.add(line.charAt(at));
                }
            }
        }
        return out;
    }

    /** Раскладка словами — для подсказки в контексте: она должна их видеть. */
    public static String layout() {
        return """
                й ц у к е н г ш щ з х ъ
                 ф ы в а п р о л д ж э
                  я ч с м и т ь б ю""";
    }
}
