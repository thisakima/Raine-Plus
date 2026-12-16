package ru.rainedev.raine.phone;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StyleWatchdogTest {

    private final StyleWatchdog watchdog = new StyleWatchdog();

    @Test
    void findsThePeriodBetweenThoughtsInCasualText() {
        assertTrue(watchdog.periodGlue("да помню я. всё равно рано"));
        assertTrue(watchdog.periodGlue("Я дома.  Сейчас выйду"));
        assertTrue(watchdog.periodGlue("I'm nearby.\nI'll wait here"));
        assertFalse(watchdog.periodGlue("да помню я... всё равно рано"));
        assertFalse(watchdog.periodGlue("я дома."));
    }

    @Test
    void diagnosticIgnoresAbbreviationsLinksAndCode() {
        assertFalse(watchdog.periodGlue("в 18.30 на ул. Тверской у памятника А. С. Пушкину"));
        assertFalse(watchdog.periodGlue("книги, кассеты и т. п. лежат там"));
        assertFalse(watchdog.periodGlue("глянь https://example.org/" + "x".repeat(250)));
        assertFalse(watchdog.periodGlue("вот `print('a. b')`"));
        assertTrue(watchdog.periodGlue("глянь https://example.org. потом напиши мне"));
    }

    @Test
    void verbatimEchoOfHisPhraseIsDetected() {
        // «ты сам сказал» → «ты сам сказал, вот именно»: дословный повтор его фразы
        assertTrue(watchdog.echoes("ты сам сказал, вот именно", "ты сам сказал только что"));
    }

    @Test
    void shortHerReplyInsideHisLongPhraseIsEcho() {
        assertTrue(watchdog.echoes("ты заебала со своими тупыми вопросами",
                "слушай, да ты заебала со своими тупыми вопросами, честно"));
    }

    @Test
    void ownWordsAnsweringThePointAreNotEcho() {
        assertFalse(watchdog.echoes("иди мышей лови тогда", "ты сам сказал только что"));
        assertFalse(watchdog.echoes("ну ок", "ты сам сказал только что"));
    }

    @Test
    void shortCommonWordsAreNeverEcho() {
        assertFalse(watchdog.echoes("да", "да ты че"));
        assertFalse(watchdog.echoes("что", "что случилось"));
    }

    @Test
    void nullAndBlankAreNotEcho() {
        assertFalse(watchdog.echoes(null, "ты сам сказал только что"));
        assertFalse(watchdog.echoes("ты сам сказал, вот именно", null));
        assertFalse(watchdog.echoes("", ""));
    }

    @Test
    void caseAndPunctuationDoNotHideEcho() {
        assertTrue(watchdog.echoes("Ты Сам Сказал, вот именно!!", "ты сам сказал только что"));
    }
}
