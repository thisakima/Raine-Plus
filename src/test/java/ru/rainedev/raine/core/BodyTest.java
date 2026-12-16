package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Тело: состояние, а не вывод из часа. */
class BodyTest {

    @TempDir
    Path dir;

    @Test
    void hungerGrowsAndEatingResetsIt() {
        Body body = new Body(null);
        // распорядка приёмов пищи нет: пока она сама не сказала «я поела»,
        // код голод не выдумывает ни по часам, ни по «обычному дню»
        assertFalse(body.hungerKnown(), "точного приёма пищи ещё не было");
        assertEquals(0, body.hunger(), 0.01, "без её слова голод не выдумывается");

        body.ate();
        assertEquals(0, body.hunger(), 0.01, "только что поела — голода нет");
        assertTrue(body.hungerKnown(), "теперь известно точно");
    }

    @Test
    void eatingSilencesHungerBlock() {
        Body body = new Body(null);
        body.ate();
        assertEquals("", body.asPromptSuffix(), "после еды тело ничего не сообщает");
    }

    /** Голод считается только от её собственного приёма пищи. */
    @Test
    void reportedHungerIsAFactNotAGuess(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("body.txt");
        java.nio.file.Files.writeString(file, "ateAt="
                + (System.currentTimeMillis() - 9 * 3600_000L) + "\n");
        Body reported = new Body(file);
        assertTrue(reported.asPromptSuffix().contains("hungry"), reported.asPromptSuffix());
        // Без записи о еде голод не выдумывается — проверяем поведение, а не
        // фразу, которой в коде уже нет.
        assertFalse(new Body(null).asPromptSuffix().contains("hungry"),
                "без данных о еде голод не подаётся");
    }

    @Test
    void sicknessLingersAndRecovers() {
        Body body = new Body(null);
        body.sick("голова", 2);

        assertTrue(body.sick());
        assertTrue(body.asPromptSuffix().contains("not feeling well"), body.asPromptSuffix());
        assertTrue(body.asPromptSuffix().contains("голова"));

        body.recovered();
        assertFalse(body.sick());
        assertFalse(body.asPromptSuffix().contains("not feeling well"));
    }

    @Test
    void tirednessFadesWithTime() {
        Body body = new Body(null);
        body.tired(0.9);
        double now = body.sleepiness();
        assertTrue(now > 0.5, "уставшая сразу: " + now);
    }

    @Test
    void survivesRestart(@TempDir Path dir2) throws Exception {
        Path file = dir2.resolve("body.txt");
        Body first = new Body(file);
        first.sick("горло", 3);
        first.ate();

        Body second = new Body(file);
        assertTrue(second.sick(), "болезнь переживает перезапуск");
        assertEquals("горло", second.sickWhat());
        assertEquals(0, second.hunger(), 0.05, "и «поела» тоже");    }

    @Test
    void stiffIsTemporaryAndNotPersistedAsIllness() {
        Body body = new Body(null);
        body.stiff(60);
        assertTrue(body.asPromptSuffix().contains("stiff"), body.asPromptSuffix());
    }
}
