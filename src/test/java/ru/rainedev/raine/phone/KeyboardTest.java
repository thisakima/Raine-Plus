package ru.rainedev.raine.phone;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Карта клавиатуры: промах пальца должен попадать на соседнюю клавишу,
 * а не в случайную букву алфавита.
 */
class KeyboardTest {

    @Test
    void eachLetterHasNeighbours() {
        for (char c : "йцукенгшщзхъфывапролджэячсмитьбю".toCharArray()) {
            List<Character> around = Keyboard.neighbours(c);
            assertFalse(around.isEmpty(), "у буквы " + c + " должны быть соседи");
            assertFalse(around.contains(c), "буква не сосед сама себе: " + c);
        }
    }

    @Test
    void neighboursAreRealKeysOnTheSameBoard() {
        // соседи берутся только из своей раскладки: русская буква не может
        // «промахнуться» в латинскую, это уже переключение языка, а не палец
        for (char c : "привет".toCharArray()) {
            for (char neighbour : Keyboard.neighbours(c)) {
                assertTrue("йцукенгшщзхъфывапролджэячсмитьбю".indexOf(neighbour) >= 0,
                        "сосед русской буквы " + c + " должен быть русским: " + neighbour);
            }
        }
    }

    @Test
    void neighboursAreCloseNotOppositeSides() {
        // «а» стоит в среднем ряду слева. Соседи — вокруг неё, а не «ъ» с
        // противоположного края: иначе это не промах, а случайная замена
        List<Character> aroundA = Keyboard.neighbours('а');
        assertTrue(aroundA.contains('ф') || aroundA.contains('п') || aroundA.contains('ы'),
                "вокруг «а» должны быть её настоящие соседи: " + aroundA);
        assertFalse(aroundA.contains('ъ'), "«ъ» с другого края клавиатуры — не сосед: " + aroundA);
    }

    @Test
    void latinLettersWorkToo() {
        List<Character> around = Keyboard.neighbours('q');
        assertFalse(around.isEmpty(), "латиница тоже на клавиатуре");
        assertTrue(around.contains('w') || around.contains('a'),
                "у q соседи w и a: " + around);
    }

    @Test
    void nonLettersHaveNoNeighbours() {
        assertTrue(Keyboard.neighbours('1').isEmpty());
        assertTrue(Keyboard.neighbours(' ').isEmpty());
        // эмодзи — суррогатная пара, а не одна буква на клавиатуре
        assertTrue(Keyboard.neighbours('\uD83D').isEmpty());
    }

    @Test
    void layoutIsReadable() {
        // раскладка показывается ей в контексте — она должна быть непустой и
        // содержать все буквы, а не обрезаться на середине
        String layout = Keyboard.layout();
        assertNotNull(layout);
        for (char c : "йцукенгшщзхъфывапролджэячсмитьбю".toCharArray()) {
            assertTrue(layout.indexOf(c) >= 0, "в раскладке нет буквы " + c);
        }
    }
}
