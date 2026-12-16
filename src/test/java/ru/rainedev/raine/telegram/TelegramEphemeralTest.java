package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;

import it.tdlight.jni.TdApi;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Звонок — новое действие, а не повтор уже отправленного сообщения. */
class TelegramEphemeralTest {

    @Test
    void repeatedCallIsNotMistakenForADuplicateMessage() {
        var requests = new Counting();
        var me = new TdApi.User();
        me.id = 1;
        var telegram = new Telegram(requests, CompletableFuture.completedFuture(me),
                "Yukiko", new TelegramDelivery(null));
        var protocol = new TdApi.CallProtocol(true, true, 92, 92, new String[] {"8.0.0"});

        telegram.ephemeral(new TdApi.CreateCall(2, protocol, false));
        telegram.ephemeral(new TdApi.CreateCall(2, protocol, false));

        // журнал доставки отбил бы второй вызов как «Not repeated»
        assertEquals(List.of("CreateCall", "CreateCall"), requests.kinds);
    }

    private static final class Counting implements Telegram.Requests {
        private final List<String> kinds = new ArrayList<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request) {
            kinds.add(request.getClass().getSimpleName());
            return CompletableFuture.completedFuture((T) new TdApi.CallId(7));
        }
    }
}
