package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.LocalTime;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Внутренние порывы: материал «из ничего», из которого она сама решает,
 * что делать. Код не приказывает — тест закрепляет формулировки.
 */
class InnerLifeTest {

    @TempDir
    Path dir;

    /**
     * Фиксированные часы нужны только чтобы расписание не убегало вперёд
     * между due(): час суток порывы больше не режет.
     */
    private static final java.time.Clock EVENING = java.time.Clock.fixed(
            java.time.Instant.parse("2026-12-08T16:00:00Z"), java.time.ZoneId.of("Europe/Moscow"));

    private InnerLife life(Path bookmarksFile, long seed) {
        var diary = new ru.rainedev.raine.memory.Diary(dir.resolve("diary"));
        diary.save("вчера ходили на набережную и пили кофе у воды", new double[] {1, 0});
        var residue = new ru.rainedev.raine.core.EmotionalResidue(dir.resolve("residue.txt"));
        return new InnerLife(diary, new RecentActivity(null), residue, bookmarksFile,
                new Random(seed), EVENING);
    }

    @Test
    void impulsesAreMaterialNotOrders() {
        InnerLife life = life(null, 7);
        life.due(); // расставить расписание
        // форсируем: дергаем несколько раз с разными сидами — все формулировки
        // должны быть «всплыло», без директив
        boolean sawAny = false;
        for (long seed = 0; seed < 30; seed++) {
            InnerLife l = life(null, seed);
            List<Notification> impulses = l.due();
            for (Notification n : impulses) {
                sawAny = true;
                String text = n.text().toLowerCase(java.util.Locale.ROOT);
                assertFalse(text.contains("open the browser"), text);
                assertFalse(text.contains("you should"), text);
                assertFalse(text.contains("go to"), text);
                assertFalse(text.contains("check tiktok now"), text);
                assertTrue(n.ownText(), "порыв — её собственная мысль");
                assertTrue(n.impulse(), "порыв помечен как порыв");
            }
        }
        assertTrue(sawAny, "хотя бы один порыв должен родиться");
    }

    @Test
    void noQuietHoursByClock() {
        // расписания дня больше нет: порывы приходят и в 3 часа ночи,
        // пока она бодрствует; спит она только по своему #rest
        for (int hour = 0; hour < 24; hour++) {
            assertFalse(InnerLife.inQuietHours(LocalTime.of(hour, 0)),
                    "час " + hour + ": тихих часов по расписанию нет");
        }
    }

    @Test
    void dayFactorIsNeutralAtEveryHour() {
        assertEquals(1.0, InnerLife.dayFactor(LocalTime.of(19, 0)));
        assertEquals(1.0, InnerLife.dayFactor(LocalTime.of(11, 0)));
        assertEquals(1.0, InnerLife.dayFactor(LocalTime.of(3, 0)));
    }

    @Test
    void dueRespectsSchedule() {
        InnerLife life = life(null, 7);
        // первый вызов расставляет расписание; сразу второй — пусто
        life.due();
        assertTrue(life.due().isEmpty(), "только что был порыв — следующий не сразу");
    }

    @Test
    void bookmarkBecomesAMemoryNotATask(@TempDir Path dir2) throws Exception {
        Path bookmarks = dir2.resolve("bookmarks.txt");
        java.nio.file.Files.writeString(bookmarks,
                "рецепт сырников\thttps://example.com/recipe\n");
        boolean found = false;
        for (long seed = 0; seed < 50 && !found; seed++) {
            InnerLife l = life(bookmarks, seed);
            for (Notification n : l.due()) {
                if (n.text().contains("bookmarking")) {
                    found = true;
                    String text = n.text().toLowerCase(java.util.Locale.ROOT);
                    assertTrue(text.contains("maybe"), "мягкая формулировка: " + text);
                }
            }
        }
        assertTrue(found, "закладка должна всплывать среди источников");
    }

    /**
     * Скука — это источник порыва, а не украшение промпта.
     * <p>
     * Без него все поводы приходили из прошлого (дневник, закладки, след дня),
     * и «нечего делать, пойду гляну, что у людей» не рождалось вовсе. Здесь
     * проверяется ровно это: при скуке порыв зовёт к людям, без неё — нет.
     */
    @Test
    void boredomSendsHerToPeople() {
        // Часы в тесте зафиксированы, поэтому расписание не идёт вперёд и
        // повторный due() на том же экземпляре всегда пуст. Как и в соседней
        // проверке — новый экземпляр на каждую попытку, разные сиды: нужен
        // хотя бы один, где выпадет именно скука.
        boolean sawPeople = false;
        for (long seed = 0; seed < 40 && !sawPeople; seed++) {
            InnerLife bored = life(null, seed);
            bored.bored(() -> true);
            for (Notification n : bored.due()) {
                String text = n.text().toLowerCase(java.util.Locale.ROOT);
                if (text.contains("restless") || text.contains("what's going on with people")) {
                    sawPeople = true;
                }
                // и это по-прежнему не приказ: «could», а не «go and do»
                assertFalse(text.contains("you should"), text);
            }
        }
        assertTrue(sawPeople, "скучно — значит порыв зовёт к людям");
    }

    @Test
    void noBoredomMeansNoBoredImpulse() {
        for (long seed = 0; seed < 40; seed++) {
            InnerLife calm = life(null, seed);
            calm.bored(() -> false);
            for (Notification n : calm.due()) {
                String text = n.text().toLowerCase(java.util.Locale.ROOT);
                assertFalse(text.contains("nothing's happening and you're restless"), text);
            }
        }
    }
}
