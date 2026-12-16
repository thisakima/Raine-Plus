package ru.rainedev.raine.phone;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;
import org.junit.jupiter.api.Test;

/** Опечатки: промах пальца, а не правка смысла. */
class TyposTest {

    @Test
    void neverTouchesLinksHandlesOrNumbers() {
        for (long seed = 0; seed < 200; seed++) {
            String text = "смотри https://t.me/raine_dev и пиши @your_username 12345";
            String typed = Typos.maybe(text, 1.0, new Random(seed));
            assertTrue(typed.contains("https://t.me/raine_dev"), typed);
            assertTrue(typed.contains("@your_username"), typed);
            assertTrue(typed.contains("12345"), typed);
        }
    }

    @Test
    void shortWordsSurvive() {
        // «да», «ну», «ок» — испортить значит сказать другое слово
        String typed = Typos.maybe("да ну ок", 1.0, new Random(3));
        assertEquals("да ну ок", typed);
    }

    @Test
    void atMostOneTypoPerMessage() {
        for (long seed = 0; seed < 100; seed++) {
            String text = "привет как дела у тебя сегодня вечером";
            String typed = Typos.maybe(text, 1.0, new Random(seed));
            int diff = Math.abs(typed.length() - text.length());
            assertTrue(diff <= 1, "не больше одной буквы: " + typed);
            // все пробелы на месте: слова не склеиваются и не рвутся
            assertEquals(text.chars().filter(c -> c == ' ').count(),
                    typed.chars().filter(c -> c == ' ').count(), typed);
        }
    }

    @Test
    void zeroRateMeansExactText() {
        String text = "привет как дела";
        for (long seed = 0; seed < 20; seed++) {
            assertEquals(text, Typos.maybe(text, 0.0, new Random(seed)));
        }
    }

    @Test
    void wordsInsideCodeAreNeverRetyped() {
        String code = "`print( first + second )`";
        assertEquals(code, Typos.maybe(code, 1, new Random(7)));
    }

    @Test
    void emojiAndSurrogatesAreUntouched() {
        for (long seed = 0; seed < 100; seed++) {
            String text = "я 😭 сегодня просто не могу";
            String typed = Typos.maybe(text, 1.0, new Random(seed));
            assertTrue(typed.contains("😭"), "эмодзи не должен разорваться: " + typed);
        }
    }

    @Test
    void emptyAndNullAreSafe() {
        assertNull(Typos.maybe(null, 1.0, new Random(1)));
        assertEquals("", Typos.maybe("", 1.0, new Random(1)));
        assertEquals("   ", Typos.maybe("   ", 1.0, new Random(1)));
    }

    @Test
    void rateScalesFrequency() {
        int rare = 0;
        int often = 0;
        for (long seed = 0; seed < 400; seed++) {
            // подрядные сиды у java.util.Random дают почти одинаковый первый
            // nextDouble — разбавляем множителем, иначе выборка не случайна
            long spread = seed * 25214903917L + 11L;
            String text = "сегодня был очень странный день";
            if (!Typos.maybe(text, 0.01, new Random(spread)).equals(text)) rare++;
            if (!Typos.maybe(text, 0.5, new Random(spread * 31L + 7)).equals(text)) often++;
        }
        assertTrue(often > rare, "при высоком шансе опечаток больше: " + rare + " vs " + often);
        assertTrue(rare > 0, "но и при низком — иногда бывают");
    }

    /**
     * Замена буквы — на соседнюю по клавиатуре.
     * <p>
     * Это главное свойство: промах пальца уводит на ключ рядом, а не в
     * случайную букву алфавита. Раньше выбор был ровным по трём видам, и
     * «опечатка» выходила такой, какой её не делает ни одна рука.
     */
    @Test
    void wrongLetterIsTheNeighbourKey() {
        int substitutions = 0;
        for (long seed = 0; seed < 300; seed++) {
            String text = "нормально";
            String typed = Typos.maybe(text, 1.0, new Random(seed * 7919L + 3));
            if (typed.length() != text.length()) {
                continue;   // это было задвоение или пропуск, не замена
            }
            int at = -1;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) != typed.charAt(i)) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                continue;
            }
            // Перестановка двух соседних букв — не замена: «нормально» →
            // «онрмально». Её проверять нечем, кроме самой перестановки.
            if (at + 1 < text.length() && typed.charAt(at) == text.charAt(at + 1)
                    && typed.charAt(at + 1) == text.charAt(at)) {
                continue;
            }
            substitutions++;
            assertTrue(Keyboard.neighbours(text.charAt(at)).contains(typed.charAt(at)),
                    "«" + text.charAt(at) + "» промахнулась в «" + typed.charAt(at)
                            + "», а это не соседняя клавиша: " + typed);
        }
        assertTrue(substitutions > 20, "замен должно быть достаточно для проверки: " + substitutions);
    }
}
