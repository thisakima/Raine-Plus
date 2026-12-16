package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.tdlight.jni.TdApi;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * «Нет премиума» и «не удалось узнать» — разные вещи.
 * <p>
 * Раньше isPremium() глотал сетевую ошибку и возвращал false: связь моргнула —
 * и на вопрос «у тебя премиум ещё есть?» она отвечала бы «нет, кончился»,
 * хотя подписка была. А сам статус вообще не попадал в её контекст, так что
 * ответ в любом случае был догадкой.
 */
class PremiumStatusTest {

    private static final long SELF_ID = 7;

    /** Отвечает на GetUser заданным премиумом, либо падает «нет связи». */
    private static final class FakeTdlib implements Telegram.Requests {
        private final Boolean premiumOrNull;

        FakeTdlib(Boolean premiumOrNull) {
            this.premiumOrNull = premiumOrNull;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request) {
            if (premiumOrNull == null) {
                return CompletableFuture.failedFuture(new IllegalStateException("нет связи"));
            }
            var user = new TdApi.User();
            user.id = SELF_ID;
            user.isPremium = premiumOrNull;
            return CompletableFuture.completedFuture((T) user);
        }
    }

    private static Telegram telephone(Boolean premiumOrNull) {
        var me = new TdApi.User();
        me.id = SELF_ID;
        var delivery = new TelegramDelivery(null, Clock.systemUTC(), Duration.ofMillis(5), Duration.ZERO);
        delivery.connection(true);
        return new Telegram(new FakeTdlib(premiumOrNull),
                CompletableFuture.completedFuture(me), "Yukiko", delivery);
    }

    /** Недоступный запрос — «не знаю», а не «нет». */
    @Test
    void networkFailureIsUnknownNotFalse() {
        var telegram = telephone(null);

        assertTrue(telegram.premiumIfKnown().isEmpty(),
                "при сбое связи статус должен быть неизвестен");
        assertFalse(telegram.isPremium(),
                "для инструментов прежнее поведение остаётся: считаем, что премиума нет");
    }

    @Test
    void expiredPremiumIsReportedAsFalse() {
        var telegram = telephone(false);

        assertEquals(Boolean.FALSE, telegram.premiumIfKnown().orElseThrow(),
                "подписка кончилась — это точный ответ");
        assertFalse(telegram.isPremium());
    }

    @Test
    void activePremiumIsReportedAsTrue() {
        var telegram = telephone(true);

        assertEquals(Boolean.TRUE, telegram.premiumIfKnown().orElseThrow());
        assertTrue(telegram.isPremium());
    }
}