package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** Память тускнеет со временем, как у человека — но важное помнится живым. */
class DiaryFadeTest {

    /** id = эпоха записи в секундах. */
    private static DiaryEntry entryAt(String id, double score, int usageCount) {
        return new DiaryEntry(id, "какая-то запись", new double[] {1, 0, 0},
                new DiaryEntry.Metadata(score, 0, "never", usageCount));
    }

    private static long nowMillis() {
        return System.currentTimeMillis();
    }

    @Test
    void freshEntryDoesNotFade() {
        // 29 дней — последний день перед границей «месяц»; вчерашняя запись
        // не проверяла границу вовсе.
        String id = String.valueOf(nowMillis() / 1000 - 29L * 86_400);
        assertEquals(1.0, Diary.fadeFactor(entryAt(id, 0, 0), nowMillis()),
                "месяц — граница: свежая память не тускнеет");
    }

    @Test
    void oldUnusedEntryFades() {
        // год назад, ни разу не использована
        String id = String.valueOf(nowMillis() / 1000 - 365L * 86_400);
        double fade = Diary.fadeFactor(entryAt(id, 0, 0), nowMillis());
        assertTrue(fade < 0.01, "год нетронутой памяти почти нет: " + fade);
    }

    @Test
    void usedEntryFadesSlower() {
        // год назад, но к ней возвращались
        String id = String.valueOf(nowMillis() / 1000 - 365L * 86_400);
        double unused = Diary.fadeFactor(entryAt(id, 0, 0), nowMillis());
        double used = Diary.fadeFactor(entryAt(id, 0.5, 3), nowMillis());
        assertTrue(used > unused * 10, "обращения поддерживают след: used=" + used + ", unused=" + unused);
    }

    @Test
    void handcraftedIdsNeverFade() {
        // рукотворные/тестовые записи (id=1000 — «1970+1с») не тускнят:
        // их «возраст» в полвека ничего осмысленного не значит
        assertEquals(1.0, Diary.fadeFactor(entryAt("1000", 0, 0), nowMillis()));
        assertEquals(1.0, Diary.fadeFactor(entryAt("0", 0, 0), nowMillis()));
    }

    @Test
    void entriesFromTheFutureNeverFade() {
        // будущее время (часовой пояс, кривые часы) — не тускним
        String id = String.valueOf(nowMillis() / 1000 + 86_400);
        assertEquals(1.0, Diary.fadeFactor(entryAt(id, 0, 0), nowMillis()));
    }
}
