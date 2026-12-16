package ru.rainedev.raine.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Насколько небрежно набрано сообщение — решает она сама.
 * <p>
 * Раньше частота опечаток была целиком за кодом: место и час. Теперь у неё
 * есть поле typos, и эти проверки закрепляют, что оно действительно двигает
 * частоту: 0 — чисто, 1 — как обычно, 2 — заметно чаще.
 * <p>
 * Считаем частоту напрямую, а не через отправку: отправка спит паузу печати
 * (от 0.6 с на сообщение), и сотня прогонов держала бы всю сборку минутами,
 * ничего не проверяя сверх того же числа.
 */
class TypoChoiceTest {

    private static TypingRhythm brisk() {
        var rhythm = new TypingRhythm(new Random(1));
        rhythm.contextFactor(() -> 2.0);   // вечер дома, быстро
        rhythm.speedFactor(() -> 2.0);
        return rhythm;
    }

    private static TypingRhythm exhausted() {
        var rhythm = new TypingRhythm(new Random(1));
        rhythm.contextFactor(() -> 0.2);   // под партой или ночью
        rhythm.speedFactor(() -> 0.7);
        return rhythm;
    }

    @Test
    void zeroMeansNoTyposAtAll() {
        // перечитала и набрала чисто — важно, адрес, сумма
        assertEquals(0.0, TelegramTools.typoRate(brisk(), 0), 1e-9);
        assertEquals(0.0, TelegramTools.typoRate(exhausted(), 0), 1e-9);
    }

    @Test
    void usualRateMatchesWhereSheIs() {
        // 1 — «как обычно здесь и сейчас»: ровно базовая частота, без надбавок
        assertEquals(brisk().typoRate(), TelegramTools.typoRate(brisk(), 1), 1e-9);
        assertEquals(exhausted().typoRate(), TelegramTools.typoRate(exhausted(), 1), 1e-9);
    }

    @Test
    void sloppierMeansMoreEvenWhenSheIsBrisk() {
        // Здесь была настоящая ошибка: частота считалась как base * scale, и у
        // бодрой база почти нулевая — значит «на ходу, полусон» не меняло
        // ничего. Теперь надбавка не зависит от того, насколько база мала.
        double briskUsual = TelegramTools.typoRate(brisk(), 1);
        double briskSloppy = TelegramTools.typoRate(brisk(), 2);
        assertTrue(briskSloppy > briskUsual,
                "typos=2 должно повышать частоту и у бодрой: " + briskUsual + " → " + briskSloppy);
        assertTrue(briskSloppy >= 0.05, "надбавка должна быть заметной: " + briskSloppy);
    }

    @Test
    void sloppierNeverGoesPastAQuarter() {
        // чаще четверти рука не промахивается, а не работает: иначе каждая
        // фраза превращалась бы в кашу из букв
        assertTrue(TelegramTools.typoRate(exhausted(), 2) <= 0.25);
        assertTrue(TelegramTools.typoRate(exhausted(), 10) <= 0.25, "множитель ограничен сверху");
    }

    @Test
    void negativeScaleIsTreatedAsClean() {
        assertEquals(0.0, TelegramTools.typoRate(brisk(), -5), 1e-9);
    }

    @Test
    void rateIsOrderedAcrossScales() {
        // 0 < 1 < 2 — всегда, в любом состоянии: иначе выбор модели
        // перестаёт что-либо значить
        for (TypingRhythm rhythm : new TypingRhythm[] {brisk(), exhausted()}) {
            double zero = TelegramTools.typoRate(rhythm, 0);
            double one = TelegramTools.typoRate(rhythm, 1);
            double two = TelegramTools.typoRate(rhythm, 2);
            assertTrue(zero <= one, "0 не больше 1: " + zero + " vs " + one);
            assertTrue(one < two, "1 меньше 2: " + one + " vs " + two);
        }
    }
}
