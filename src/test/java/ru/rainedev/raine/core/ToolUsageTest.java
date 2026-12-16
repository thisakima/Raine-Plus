package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Учёт использования инструментов: без него выбор дрейфует к привычным
 * тулзам, и подарки/опросы/сторис выпадают из жизни молча.
 */
class ToolUsageTest {

    /** static state между тестами гасим: каждый тест начинает с чистого счётчика. */
    private void reset() {
        ToolUsage.store(null);
    }

    /** Последний тест не должен оставлять store на удалённый @TempDir: иначе
     *  следующий инструментальный вызов в другом тесте воскресит каталог. */
    @AfterEach
    void detachStore() {
        ToolUsage.store(null);
    }

    @Test
    void successfulCallsAreRecordedWithTime() {
        reset();
        assertTrue(ToolUsage.lastUsed("send_gift") == null, "не вызван — даты нет");
        ToolUsage.record("send_gift");
        Instant at = ToolUsage.lastUsed("send_gift");
        assertNotNull(at, "вызов записан");
        assertTrue(Duration.between(at, Instant.now()).compareTo(Duration.ofMinutes(1)) < 0,
                "отметка — только что");
    }

    @Test
    void lifecycleToolsAreNeverReportedStale() {
        reset();
        // механика обмена давно не звалась — и всё равно не «забытая»:
        // wait/pause/ask — часть разговора, а не привычка
        ToolUsage.record("wait");
        ToolUsage.record("pause");
        ToolUsage.record("ask");
        ToolUsage.record("open_chat_by_id");
        assertTrue(ToolUsage.stale(Instant.now().plus(Duration.ofDays(8))).isEmpty(),
                "служебные не попадают в забытые даже через неделю");
    }

    /**
     * Порог «давно не пользовалась» проверяется сдвигом времени, а не
     * ожиданием недели: stale(Instant) принимает «сейчас» именно для этого.
     * <p>
     * Раньше тест был пустым: два одинаковых вызова stale(Instant.now())
     * и комментарии, что проверить порог «нельзя». Баг, при котором stale()
     * всегда возвращал пусто, такой тест проходил бы с зелёным.
     */
    @Test
    void staleReportsOnlyOldEnoughEntries() {
        reset();
        ToolUsage.record("send_gift");

        assertTrue(ToolUsage.stale(Instant.now()).isEmpty(), "только что — не «давно»");

        // через сутки — всё ещё свежо, неделя не прошла
        Instant tomorrow = Instant.now().plus(Duration.ofDays(1));
        assertTrue(ToolUsage.stale(tomorrow).isEmpty(), "сутки — ещё не заброшено");

        // через восемь дней — уже «давно»
        Instant weekLater = Instant.now().plus(Duration.ofDays(8));
        Map<String, Duration> stale = ToolUsage.stale(weekLater);
        assertTrue(stale.containsKey("send_gift"),
                "спустя неделю инструмент обязан попасть в забытые: " + stale);
        assertTrue(stale.get("send_gift").toDays() >= 7,
                "и срок должен быть честным: " + stale.get("send_gift"));
    }

    @Test
    void neverUsedListsUnregisteredKnownTools() {
        reset();
        ToolUsage.known("send_gift");
        ToolUsage.known("create_poll");
        ToolUsage.known("send_telegram_message");
        ToolUsage.record("send_telegram_message");

        var never = ToolUsage.neverUsed(ToolUsage.knownNames());
        assertTrue(never.contains("send_gift"));
        assertTrue(never.contains("create_poll"));
        assertFalse(never.contains("send_telegram_message"), "вызывался — в «никогда» не входит");
    }

    @Test
    void staleBlockCombinesStaleAndNeverUsed() throws Exception {
        reset();
        ToolUsage.known("create_poll");
        ToolUsage.known("send_gift");
        ToolUsage.record("send_gift");
        String block = ToolUsage.staleBlock(ToolUsage.knownNames());
        // свежая запись send_gift не «давно», но create_poll — ни разу:
        // попадает в блок как «не пользуешься»
        assertTrue(block.contains("#create_poll"), block);
        assertFalse(block.contains("#send_gift"), block);
    }

    @Test
    void staleBlockInformsWithoutDirecting() {
        reset();
        ToolUsage.known("create_poll");
        String block = ToolUsage.staleBlock(ToolUsage.knownNames());
        // код не приказывает и не советует: ни «стоит сделать», ни «не делать».
        // Решение — всегда её; блок только о существовании тулз
        assertTrue(block.contains("they exist"), block);
        assertTrue(block.contains("yours to decide"), block);
        // не содержит ни одного директивного оборота
        assertFalse(block.toLowerCase().contains("should"), block);
        assertFalse(block.toLowerCase().contains("consider"), block);
        assertFalse(block.toLowerCase().contains("try"), block);
        assertFalse(block.toLowerCase().contains("worth"), block);
        assertFalse(block.toLowerCase().contains("not a duty"), block);
        assertFalse(block.toLowerCase().contains("don't force"), block);
    }

    @Test
    void staleBlockIsEmptyWithoutData() {
        reset();
        assertEquals("", ToolUsage.staleBlock(Set.of()), "нечем напоминать — блок пуст");
    }

    @Test
    void usageSurvivesRestart(@TempDir java.nio.file.Path dir) throws Exception {
        Path file = dir.resolve("tool_usage.txt");
        ToolUsage.store(file);
        ToolUsage.record("send_gift");
        ToolUsage.record("react_with_emoji");
        ToolUsage.flush();

        // «перезапуск»: счётчик читается из файла заново
        ToolUsage.store(file);
        assertNotNull(ToolUsage.lastUsed("send_gift"), "история живёт после рестарта");
        assertNotNull(ToolUsage.lastUsed("react_with_emoji"));
        assertEquals(2, ToolUsage.distinctUsed());
    }

    @Test
    void knownNamesExcludeLifecycle() {
        reset();
        ToolUsage.known("wait");
        ToolUsage.known("pause");
        ToolUsage.known("send_gift");
        var names = ToolUsage.knownNames();
        assertFalse(names.contains("wait"), "служебные в списке не нужны");
        assertTrue(names.contains("send_gift"));
    }

    @Test void aRejectedActionDoesNotCountAsSuccessfulUsage() {
        reset();
        var call = new ru.rainedev.raine.llm.ToolCall("a", "function",
                new ru.rainedev.raine.llm.ToolCall.Function("write_diary", "{}"));
        var tools = new Toolbox(Tool.simple("write_diary", "", a -> "The diary isn't available right now."));
        tools.invoke(java.util.List.of(call));
        assertNull(ToolUsage.lastUsed("write_diary"));
        tools.add(Tool.simple("write_diary", "", a -> "Diary page written."));
        tools.invoke(java.util.List.of(call));
        assertNotNull(ToolUsage.lastUsed("write_diary"));
    }
}
