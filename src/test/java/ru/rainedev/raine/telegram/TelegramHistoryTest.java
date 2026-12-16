package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TelegramHistoryTest {

    private static final long CHAT = 7L;

    @Test
    void overlappingPagesDoNotHideMessagesOrLoopOnTheOldestOne() {
        AtomicInteger calls = new AtomicInteger();
        var messages = Telegram.collectHistory(30, (from, size) -> switch (calls.incrementAndGet()) {
            case 1 -> {
                assertEquals(0L, from);
                yield new TdApi.Message[]{message(30), message(20)};
            }
            case 2 -> {
                assertEquals(20L, from);
                yield new TdApi.Message[]{message(20), message(10)};
            }
            case 3 -> {
                assertEquals(10L, from);
                yield new TdApi.Message[]{message(10)};
            }
            default -> throw new AssertionError("History cursor stopped progressing");
        });
        assertEquals(List.of(10L, 20L, 30L), messages.stream().map(m -> m.id).toList());
        assertEquals(3, calls.get());
    }

    /**
     * Чат с сообщениями 10, 20, 30, 40, 50. Как и TDLib, страница отдаётся
     * от курсора включительно, от новых к старым.
     */
    private static final class HistoryTdlib implements Telegram.Requests {
        final TelegramDelivery delivery =
                new TelegramDelivery(null, Clock.systemUTC(), Duration.ofSeconds(1), Duration.ZERO);

        @Override
        @SuppressWarnings("unchecked")
        public <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request) {
            if (!(request instanceof TdApi.GetChatHistory history)) {
                throw new AssertionError("Листанию вверх нужен только GetChatHistory, а пришёл "
                        + request.getClass().getSimpleName());
            }
            long from = history.fromMessageId == 0 ? Long.MAX_VALUE : history.fromMessageId;
            var page = new java.util.ArrayList<TdApi.Message>();
            for (long id = 50; id >= 10 && page.size() < history.limit; id -= 10) {
                if (id <= from) page.add(message(id));
            }
            return CompletableFuture.completedFuture((T) new TdApi.Messages(page.size(), page.toArray(new TdApi.Message[0])));
        }
    }

    private static Telegram telegram() {
        var me = new TdApi.User();
        me.id = 1;
        var tdlib = new HistoryTdlib();
        tdlib.delivery.connection(true);
        return new Telegram(tdlib, CompletableFuture.completedFuture(me), "Yukiko", tdlib.delivery);
    }

    private static List<Long> ids(List<TdApi.Message> messages) {
        return messages.stream().map(message -> message.id).toList();
    }

    @Test
    void cursorInThePageDoesNotTakeThePlaceOfAnOlderMessage() {
        // 50 — последнее сообщение чата, TDLib включает его в первую страницу:
        // «два старше» — это 30 и 40, а не 40 и «одно место съедено»
        assertEquals(List.of(30L, 40L), ids(telegram().historyBefore(CHAT, 50, 2)));
    }

    @Test
    void oneMessageOlderThanTheLastOneIsStillOneMessage() {
        // при limit=1 место уходило курсору — и листание отвечало «старше ничего нет»
        assertEquals(List.of(40L), ids(telegram().historyBefore(CHAT, 50, 1)));
    }

    @Test
    void cursorBetweenMessagesGivesTheFullPageAnyway() {
        assertEquals(List.of(20L, 30L), ids(telegram().historyBefore(CHAT, 35, 2)));
    }

    @Test
    void nothingBeforeTheOldestMessage() {
        assertTrue(telegram().historyBefore(CHAT, 10, 5).isEmpty());
    }

    private static TdApi.Message message(long id) {
        var message = new TdApi.Message();
        message.id = id;
        message.chatId = CHAT;
        return message;
    }
}
