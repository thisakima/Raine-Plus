package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.llm.Message;

class ContextCompressionTest {

    @Test
    void keepsLastFourToolResultsWholeAndTrimsOlder() {
        List<Message> snapshot = new ArrayList<>();
        snapshot.add(Message.system("system"));
        for (int i = 0; i < 8; i++) {
            snapshot.add(Message.assistant("step " + i));
            snapshot.add(Message.toolResult("id" + i, "x".repeat(5000)));
        }

        LifeLoop.compressOldToolResults(snapshot);

        List<Message> tools = snapshot.stream()
                .filter(m -> m.role() == Message.Role.TOOL).toList();
        for (int i = 0; i < tools.size(); i++) {
            boolean recent = i >= tools.size() - 4;
            if (recent) {
                assertEquals(5000, tools.get(i).content().length(),
                        "последние результаты должны остаться целыми");
            } else {
                assertTrue(tools.get(i).content().length() < 1400,
                        "старые результаты должны быть сокращены: " + tools.get(i).content().length());
                assertTrue(tools.get(i).content().contains("сокращён"));
            }
        }
    }

    @Test
    void smallResultsAreUntouched() {
        List<Message> snapshot = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            snapshot.add(Message.toolResult("id" + i, "short " + i));
        }
        LifeLoop.compressOldToolResults(snapshot);
        assertEquals("short 0", snapshot.get(0).content());
    }

    @Test
    void repeatedCompressionPreservesTheCachedPrefix() {
        List<Message> snapshot = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            snapshot.add(Message.toolResult("id" + i, "x".repeat(5000)));
        }
        LifeLoop.compressOldToolResults(snapshot);
        List<Message> once = List.copyOf(snapshot);
        LifeLoop.compressOldToolResults(snapshot);
        assertEquals(once, snapshot, "повторное сокращение не должно менять старый префикс");
    }

    private static Message withShot(int step) {
        return Message.toolResult("id" + step, "screen " + step)
                .withAttachments(List.of(new Message.Attachment("image/jpeg", new byte[] {(byte) step})));
    }

    /** Снимки экрана тяжёлые: с картинкой остаются только последние, старые — текстом. */
    @Test
    void onlyTheLatestScreenshotsKeepTheirImage() {
        List<Message> snapshot = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            snapshot.add(withShot(i));
        }

        LifeLoop.evictOldScreenshots(snapshot);

        for (int i = 0; i < 8; i++) {
            boolean recent = i >= 4;
            assertEquals(recent ? 1 : 0, snapshot.get(i).attachmentsOrEmpty().size(), "снимок " + i);
            assertEquals("screen " + i, snapshot.get(i).content(), "текст остаётся на месте");
        }
        List<Message> once = List.copyOf(snapshot);
        LifeLoop.evictOldScreenshots(snapshot);
        assertEquals(once, snapshot, "повторная уборка ничего не трогает");
    }

    @Test
    void oneMessageWithManyImagesKeepsItsLatestInsteadOfLosingAll() {
        List<Message> snapshot = new ArrayList<>();
        snapshot.add(withShot(0));
        Message album = Message.toolResult("album", "смотри")
                .withAttachments(List.of(
                        new Message.Attachment("image/jpeg", new byte[] {1}),
                        new Message.Attachment("image/jpeg", new byte[] {2}),
                        new Message.Attachment("image/jpeg", new byte[] {3}),
                        new Message.Attachment("image/jpeg", new byte[] {4}),
                        new Message.Attachment("image/jpeg", new byte[] {5})));
        snapshot.add(album);

        LifeLoop.evictOldScreenshots(snapshot);

        assertEquals(4, snapshot.get(1).attachmentsOrEmpty().size(),
                "из альбома должны остаться последние четыре картинки");
        assertEquals(5, snapshot.get(1).attachmentsOrEmpty().get(3).data()[0],
                "остались именно свежие картинки");
        assertEquals(0, snapshot.get(0).attachmentsOrEmpty().size());
        assertEquals("смотри", snapshot.get(1).content());
    }

    @Test
    void longSleepDoesNotLeaveTheModelInYesterday() {
        List<Message> snapshot = new ArrayList<>();
        snapshot.add(Message.user("chat"));
        snapshot.add(Message.user("Current local time: 2020-01-01 23:50:00 Europe/Moscow"));

        LifeLoop.refreshCurrentTime(snapshot);

        assertFalse(snapshot.get(1).content().contains("2020-01-01"),
                "после #rest время в контексте обязано обновиться: " + snapshot.get(1).content());
        assertTrue(snapshot.get(1).content().startsWith("Current local time: "));
        assertEquals("chat", snapshot.get(0).content());
    }

    @Test
    void imagesAreCountedInTokensButNotInCompression() {
        List<Message> plain = new ArrayList<>();
        plain.add(Message.toolResult("a", "коротко"));
        List<Message> withImages = new ArrayList<>(plain);
        withImages.add(withShot(1));

        assertEquals(2, LifeLoop.textTokens(plain));
        assertEquals(LifeLoop.textTokens(withImages) + LifeLoop.IMAGE_TOKENS, LifeLoop.estimatedTokens(withImages));
    }
}
