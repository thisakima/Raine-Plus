package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.core.SocialMemory;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

/** Сны: не каждую ночь, из материалов дня, держатся с утра — как у человека. */
class DreamJournalTest {

    @TempDir
    Path dir;

    private static final LlmClient DREAMER = new LlmClient() {
        @Override public String modelName() { return "test-model"; }
        @Override
        public ChatResponse chat(String systemPrompt, List<Message> history, com.fasterxml.jackson.databind.JsonNode tools) {
            Message reply = Message.assistant("снился вокзал из записей и та pasta из ленты");
            return new ChatResponse("id", "test",
                    List.of(new ChatResponse.Choice(0, reply, "stop")),
                    ChatResponse.Usage.EMPTY);
        }
        @Override
        public double[] embedding(String input) { return new double[] {1}; }
    };

    private Diary diaryWithEntries() {
        Diary diary = new Diary(dir.resolve("diary"));
        diary.save("вчера ходили на набережную", new double[] {1, 0});
        diary.save("разговор про работу", new double[] {0.9, 0});
        return diary;
    }

    @Test
    void dreamIsWrittenFromDaysMaterial() {
        // сны вероятностны; подрядные сиды дают почти одинаковый первый
        // nextDouble (квирк java.util.Random на малых сидах), поэтому сид
        // сперва разбавляем множителем
        boolean dreamed = false;
        for (long seed = 13; seed < 400 && !dreamed; seed += 17) {
            DreamJournal journal = new DreamJournal(dir.resolve("dreams"), DREAMER,
                    () -> "напиши сон", new Random(seed * 25214903917L + 11L));
            dreamed = journal.dream(diaryWithEntries(), null, null, () -> false);
        }
        assertTrue(dreamed, "из материала дня сон должен присниться");

        String fact = new DreamJournal(dir.resolve("dreams"), DREAMER, () -> "", new Random(7))
                .asMorningFact();
        assertTrue(fact.contains("<your_dream>"), fact);
        assertTrue(fact.contains("снился вокзал"), fact);
    }

    @Test
    void dreamDoesNotAlwaysHappen() {
        boolean everSkipped = false;
        for (long seed = 0; seed < 40 && !everSkipped; seed++) {
            DreamJournal journal = new DreamJournal(dir.resolve("dreams"), DREAMER,
                    () -> "напиши сон", new Random(seed));
            if (!journal.dream(diaryWithEntries(), null, null, () -> false)) {
                everSkipped = true;
            }
        }
        assertTrue(everSkipped, "сны снятся не каждую ночь");
    }

    @Test
    void noMaterialNoDream() {
        // пустой дневник и пустая сеть — сон не из чего собрать
        DreamJournal journal = new DreamJournal(dir.resolve("dreams"), DREAMER,
                () -> "напиши сон", new Random(7));
        Diary empty = new Diary(dir.resolve("diary-empty"));
        assertFalse(journal.dream(empty, new SocialMemory(null), null, () -> false));
        assertEquals("", journal.asMorningFact());
    }

    @Test
    void dreamFadesWithinADay() throws Exception {
        Path dreams = dir.resolve("dreams");
        Files.createDirectories(dreams);
        Path file = dreams.resolve(java.time.LocalDate.now() + ".txt");
        Files.writeString(file, "снился старый дом");

        DreamJournal journal = new DreamJournal(dreams, DREAMER, () -> "", new Random(7));
        assertTrue(journal.asMorningFact().contains("старый дом"), "свежий сон помнится");

        // прошло больше суток: файл тот же, но утро прошло — сон растворился
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(java.time.Duration.ofHours(17))));
        assertEquals("", journal.asMorningFact(), "сон живёт с утра до вечера, не дольше");
    }

    @Test
    void interruptedNightLeavesNoDream() {
        Path dreams = dir.resolve("dreams");
        DreamJournal journal = new DreamJournal(dreams, DREAMER, () -> "напиши сон", new Random(7));
        // её позвали или останавливают — сон не держит поток и не записывается
        assertFalse(journal.dream(diaryWithEntries(), null, null, () -> true));

        // её позвали, пока модель сочиняла сон: ответ приходит поздно —
        // записывать его уже нельзя. Сиды те же, что и в dreamIsWrittenFromDaysMaterial:
        // хотя бы один проходит вероятностный вход (считаем обращения к модели)
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        LlmClient counting = new LlmClient() {
            @Override public String modelName() { return "test-model"; }
            @Override
            public ChatResponse chat(String systemPrompt, List<Message> history,
                                     com.fasterxml.jackson.databind.JsonNode tools) {
                asked.incrementAndGet();
                return DREAMER.chat(systemPrompt, history, tools);
            }
            @Override public double[] embedding(String input) { return new double[] {1}; }
        };
        for (long seed = 13; seed < 400; seed += 17) {
            java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
            DreamJournal late = new DreamJournal(dreams, counting, () -> "напиши сон",
                    new Random(seed * 25214903917L + 11L));
            // первый опрос (до запроса) — «не позвали», второй (после ответа) — «позвали»
            BooleanSupplier wokeDuringRequest = () -> checks.incrementAndGet() >= 2;
            assertFalse(late.dream(diaryWithEntries(), null, null, wokeDuringRequest), "seed=" + seed);
        }
        assertTrue(asked.get() > 0, "хоть один сид должен дойти до модели, иначе проверка пуста");
        assertEquals("", new DreamJournal(dreams, counting, () -> "", new Random(7)).asMorningFact(),
                "поздний ответ модели не должен становиться сном");
        assertFalse(Files.exists(dreams), "файла сна быть не должно");
    }
}
