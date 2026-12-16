package ru.rainedev.raine.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Факты дня: переживают перезапуск, сообщения и браузерная печать — ключевые,
 *  вчерашний день уходит в архив, а не в мусор. */
class RecentActivityTest {

    @TempDir
    Path dir;

    private static Message assistant(String callId, String toolName) {
        return new Message(Message.Role.ASSISTANT, null,
                List.of(new ToolCall(callId, "function",
                        new ToolCall.Function(toolName, "{}"))), null, null);
    }

    private static Message toolResult(String callId, String content) {
        return new Message(Message.Role.TOOL, content, null, callId, null, null);
    }

    @Test
    void telegramSendIsAKeyEventWithRecipientAndText() {
        RecentActivity a = new RecentActivity(dir.resolve("day.txt"));
        a.add(List.of(
                assistant("1", "send_telegram_message"),
                toolResult("1", "Message sent to Акима (chat_id=1): ты где был вчера [message_id=5]")));
        String prompt = a.asPrompt(2000);
        assertTrue(prompt.contains("Акима"));
        assertTrue(prompt.contains("ты где был вчера"));
    }

    @Test
    void browserTypingIsAKeyEventWithTheText() {
        RecentActivity a = new RecentActivity(dir.resolve("day.txt"));
        a.add(List.of(
                assistant("1", "camoufox_type"),
                toolResult("1", "Введено: привет, я тебя наконец нашла. Enter нажат.")));
        String prompt = a.asPrompt(2000);
        assertTrue(prompt.contains("я тебя наконец нашла"));
    }

    @Test
    void feedKeepsTheChatVisitWithoutItsInstructionsOrPrivateThoughts() {
        var activity = new RecentActivity(null);
        activity.add(List.of(
                new Message(Message.Role.ASSISTANT, "Draft of a formal reply",
                        List.of(new ToolCall("1", "function",
                                new ToolCall.Function("open_chat_by_id", "{}"))), null, null),
                toolResult("1", "You switched to the chat Foo\nOld conversation and tool directions"),
                assistant("2", "send_telegram_message"),
                toolResult("2", "Message sent to Foo (chat_id=1): я у входа")));

        String prompt = activity.asPrompt(2000);
        assertTrue(prompt.contains("You switched to the chat Foo"), prompt);
        assertTrue(prompt.contains("я у входа"), prompt);
        assertFalse(prompt.contains("Draft of a formal reply"), prompt);
        assertFalse(prompt.contains("Old conversation and tool directions"), prompt);
    }

    @Test
    void keyEventsSurviveRestart() throws Exception {
        Path store = dir.resolve("day.txt");
        RecentActivity first = new RecentActivity(store);
        first.add(List.of(
                assistant("1", "send_telegram_message"),
                toolResult("1", "Message sent to Акима (chat_id=1): скинь ссылку [message_id=9]")));
        assertTrue(Files.exists(store));

        // перезапуск: новый экземпляр читает факты дня из файла
        RecentActivity second = new RecentActivity(store);
        String prompt = second.asPrompt(2000);
        assertTrue(prompt.contains("Акима"));
        assertTrue(prompt.contains("скинь ссылку"));
    }

    @Test
    void yesterdaysFileIsArchivedNotDiscarded() throws Exception {
        Path store = dir.resolve("day.txt");
        // дата фиксируется один раз: иначе на границе суток «вчера» в
        // подготовке и в утверждениях различались бы, и тест падал бы сам
        LocalDate yesterday = LocalDate.now().minusDays(1);
        Files.writeString(store, "day " + yesterday + "\nsend_telegram_message: писала Акиме в ВК\n", java.nio.charset.StandardCharsets.UTF_8);

        // новый день: старый файл уходит в архив, а не в никуда
        RecentActivity b = new RecentActivity(store);
        assertEquals(0, b.asPrompt(2000).length(), "вчерашнее не должно показываться как сегодняшнее");
        Path archive = dir.resolve("recent_activity-" + yesterday + ".txt");
        assertTrue(Files.exists(archive), "вчерашний день должен остаться в архиве");
        assertTrue(Files.readString(archive).contains("писала Акиме в ВК"));
    }

    @Test
    void yesterdayFactsAvailableForRecall() throws Exception {
        Path store = dir.resolve("day.txt");
        LocalDate yesterday = LocalDate.now().minusDays(1);
        Files.write(dir.resolve("recent_activity-" + yesterday + ".txt"),
                ("day " + yesterday + "\ncamoufox_type: Введено: привет, вот моя страничка\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // сегодня пусто — но вчерашний день ещё при ней
        RecentActivity a = new RecentActivity(store);
        String yesterdayPrompt = a.yesterdayFacts();
        assertTrue(yesterdayPrompt.contains("вот моя страничка"));
        assertTrue(yesterdayPrompt.startsWith("What you actually did yesterday"));
    }

    @Test
    void dayRollsOverAtMidnightDuringLongRun() throws Exception {
        Path store = dir.resolve("day.txt");
        LocalDate yesterday = LocalDate.now().minusDays(1);
        // процесс запущен вчера
        RecentActivity a = new RecentActivity(store);
        a.add(List.of(
                assistant("1", "send_telegram_message"),
                toolResult("1", "Message sent to Акима (chat_id=1): вторник [message_id=1]")));
        // «прошла полночь»: подменяем заголовок на вчерашний день
        List<String> lines = Files.readAllLines(store, java.nio.charset.StandardCharsets.UTF_8);
        lines.set(0, "day " + yesterday);
        Files.write(store, lines, java.nio.charset.StandardCharsets.UTF_8);
        // следующее действие должно открыть новый день и заархивировать старый
        a.add(List.of(
                assistant("2", "send_telegram_message"),
                toolResult("2", "Message sent to Акима (chat_id=1): среда [message_id=2]")));
        String head = Files.readString(store, java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(head.startsWith("day " + yesterday.plusDays(1)));
        assertTrue(head.contains("среда"));
        Path archive = dir.resolve("recent_activity-" + yesterday + ".txt");
        assertTrue(Files.readString(archive).contains("вторник"), "вчерашнее не должно пропасть");
    }

    @Test
    void failedSendsAreNotRecordedAsDone() {
        RecentActivity a = new RecentActivity(dir.resolve("day.txt"));
        a.add(List.of(
                assistant("1", "send_telegram_message"),
                toolResult("1", "Not executed: this moment already ended.")));
        a.add(List.of(
                assistant("2", "send_telegram_message"),
                toolResult("2", "Couldn't send: Telegram is offline.")));
        a.add(List.of(
                assistant("3", "send_telegram_message"),
                toolResult("3", "Telegram is offline, synchronizing, or an earlier action is unconfirmed.")));
        a.add(List.of(
                assistant("4", "send_telegram_message"),
                toolResult("4", "Not repeated: this action is already CONFIRMED.")));
        String prompt = a.asPrompt(2000);
        assertFalse(prompt.contains("Not executed"));
        assertFalse(prompt.contains("Couldn't send"));
        assertFalse(prompt.contains("Telegram is offline"));
        assertFalse(prompt.contains("Not repeated"));
    }

    @Test
    void styleRejectionsAreNotRecordedAsDoneEither() throws Exception {
        // результат инструмента, отклонённого за качество (эхо, слишком длинно,
        // пустое задание), начинается не с «Not executed» — и сообщение,
        // которое НЕ ушло, попадало в факты дня как отправленное
        Path store = dir.resolve("day.txt");
        RecentActivity a = new RecentActivity(store);
        a.add(List.of(
                assistant("1", "send_telegram_message"),
                toolResult("1", "Not sent: Ты зеркалишь его фразу обратно вместо ответа.")));
        a.add(List.of(
                assistant("2", "send_telegram_message"),
                toolResult("2", "Rejected: Слишком длинно (5000 символов, предел 4096).")));
        a.add(List.of(
                assistant("3", "take_photo"),
                toolResult("3", "Not sent: Опиши, что должно быть на снимке.")));

        assertEquals("", a.asPrompt(2000), "отклонённые отправки — не сделанное");
        assertFalse(Files.exists(store), "в файле дня их тоже нет");

        // контроль: настоящая отправка тем же инструментом записывается
        a.add(List.of(
                assistant("4", "send_telegram_message"),
                toolResult("4", "Message sent to Акима (chat_id=1): привет")));
        String onDisk = Files.readString(store);
        assertTrue(onDisk.contains("привет"), onDisk);
        assertFalse(onDisk.contains("Not sent"), onDisk);
        assertFalse(onDisk.contains("Rejected"), onDisk);
    }

    @Test
    void longOpenResultIsStillAKeyEvent() {
        RecentActivity a = new RecentActivity(dir.resolve("day.txt"));
        // camoufox_open возвращает адрес + до 4000 символов текста страницы —
        // раньше лимит 300 отбрасывал сам факт визита
        a.add(List.of(
                assistant("1", "camoufox_open"),
                toolResult("1", "Открыла https://vk.com/im\n\nPage text:\n" + "н".repeat(4000))));
        String prompt = a.asPrompt(2000);
        assertTrue(prompt.contains("vk.com"), "визит в ВК должен остаться фактом дня");
    }

    @Test
    void longDayKeepsRecentKeyEvents() {
        RecentActivity a = new RecentActivity(dir.resolve("day.txt"));
        for (int i = 0; i < 80; i++) {
            a.add(List.of(
                    assistant("id" + i, "send_telegram_message"),
                    toolResult("id" + i, "Message sent to chat" + i + " (chat_id=" + i + "): сообщение номер " + i)));
        }
        String prompt = a.asPrompt(6000);
        // самое свежее — на виду, самое старое вытеснено
        assertTrue(prompt.contains("сообщение номер 79"));
        assertFalse(prompt.contains("сообщение номер 0"));
    }
    @Test
    void eventThatRollsTheDayIsNotLostFromMemory() throws Exception {
        Path store = dir.resolve("day.txt");
        LocalDate yesterday = LocalDate.now().minusDays(1);
        RecentActivity a = new RecentActivity(store);
        a.add(List.of(
                assistant("1", "send_telegram_message"),
                toolResult("1", "Message sent to Акима (chat_id=1): вчерашнее [message_id=1]")));
        // «полночь»: файл помечен вчерашним днём
        List<String> lines = Files.readAllLines(store, java.nio.charset.StandardCharsets.UTF_8);
        lines.set(0, "day " + yesterday);
        Files.write(store, lines, java.nio.charset.StandardCharsets.UTF_8);
        // первое событие нового дня — именно оно открывает новый день
        a.add(List.of(
                assistant("2", "send_telegram_message"),
                toolResult("2", "Message sent to Акима (chat_id=1): первое за сегодня [message_id=2]")));
        String prompt = a.asPrompt(4000);
        assertTrue(prompt.contains("первое за сегодня"),
                "событие, открывшее новый день, должно остаться в памяти");
    }

    @Test
    void firstReadAfterMidnightArchivesYesterdayBeforeAnotherAction() throws Exception {
        var clock = new java.time.Clock() {
            java.time.Instant time = java.time.Instant.parse("2026-10-10T23:59:59Z");
            public java.time.Instant instant() { return time; }
            public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            public java.time.Clock withZone(java.time.ZoneId zone) { return java.time.Clock.fixed(time, zone); }
        };
        var store = dir.resolve("nested/day.txt");
        var a = new RecentActivity(store, clock);
        a.remember("evening");
        a.add(List.of(assistant("1", "send_telegram_message"), toolResult("1", "Message sent to Bob")));
        clock.time = clock.time.plusSeconds(2);
        assertEquals("", a.asPrompt(2000));
        assertTrue(a.yesterdayFacts().contains("Bob"));
        a.remember("morning");
        a.add(List.of(assistant("2", "send_telegram_message"), toolResult("2", "Message sent to Alice")));
        assertTrue(a.asPrompt(2000).contains("morning"));
        assertFalse(Files.readString(store).contains("Bob"));
        assertTrue(Files.readString(store).contains("Alice"));
    }

    @Test
    void mediaErrorsAreNotActivityButConfirmedAlbumsAndStoriesAre() {
        var activity = new RecentActivity(null);
        var rejected = List.of(assistant("1", "post_story"), toolResult("1", "Provide a photo_filename."),
                assistant("2", "send_album"), toolResult("2", "Album submitted; message ids are unavailable"),
                assistant("3", "send_telegram_message"), toolResult("3", "Invalid destination."));
        activity.add(rejected);
        assertEquals("", activity.asPrompt(2000));
        assertFalse(LifeLoop.anyActionHappened(rejected.getFirst().toolCallsOrEmpty(), List.of(rejected.get(1))));
        activity.add(List.of(assistant("4", "send_album"), toolResult("4", "Album sent; message_ids=[7, 8]."),
                assistant("5", "post_story"), toolResult("5", "Story posted: cat.jpg")));
        String prompt = activity.asPrompt(2000);
        assertTrue(prompt.contains("cat.jpg"), prompt);
        assertTrue(prompt.contains("message_ids=[7, 8]"), prompt);
    }

    @Test
    void rejectedTelegramActionsAreNotFacts() {
        var a = new RecentActivity(null);
        a.add(List.of(assistant("1", "comment_on_post"), toolResult("1", "This post has no comment section"),
                assistant("2", "edit_message_text"), toolResult("2", "Telegram does not allow editing that message."),
                assistant("3", "reply_to_story"), toolResult("3", "Provide chat_id, story_id and text.")));
        assertEquals("", a.asPrompt(2000));
        a.add(List.of(assistant("4", "forward_message"),
                toolResult("4", "Forward confirmed. Do not repeat it. Separate comment result: offline")));
        assertTrue(a.asPrompt(2000).contains("Forward confirmed"));
    }

    @Test
    void refusalsDoNotBecomeDailyFactsOrHabits() {
        var activity = new RecentActivity(dir.resolve("day.txt"));
        activity.add(List.of(
                assistant("1", "write_diary"), toolResult("1", "The diary isn't available right now."),
                assistant("2", "write_diary"), toolResult("2", "The page didn't come out — the words didn't come. Nothing was saved."),
                assistant("3", "call_user"), toolResult("3", "Voice bridge unavailable; no call was started."),
                assistant("4", "update_current_scene"), toolResult("4", "Use a short, single-line location and activity."),
                assistant("5", "camoufox_fill"), toolResult("5", "Give a CSS selector.")));
        assertEquals("", activity.asPrompt(1000));
        assertFalse(Files.exists(dir.resolve("day.txt")));
        assertTrue(RecentActivity.completed("call_user", "Outgoing voice call to Alex (user_id=1) started, call_id=2"));
        assertTrue(RecentActivity.completed("write_diary", "Diary page written."));
        assertTrue(RecentActivity.completed("update_current_scene", "Current scene updated."));
    }
}
