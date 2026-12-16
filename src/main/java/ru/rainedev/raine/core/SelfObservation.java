package ru.rainedev.raine.core;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Что она замечает про себя сама.
 * <p>
 * Человек к вечеру понимает: «я весь день в телефоне», «я опять никому не
 * ответила», «что-то я сегодня злая». Без этого она живёт, но не видит
 * собственного дня со стороны — а именно это делает поведение связным.
 * <p>
 * Считается по уже существующим следам: факты дня, неотвеченные, отложенное,
 * лента. Ничего не приказывает — сообщает факт, как подруга замечает вслух.
 */
public final class SelfObservation {

    private static final Logger log = LoggerFactory.getLogger(SelfObservation.class);

    /** Блок обновляется раз в 20 минут: чаще — шум, реже — уже не «сейчас». */
    private static final long REFRESH_MILLIS = 20 * 60_000L;

    private final RecentActivity activity;
    private final java.util.function.Supplier<String> unanswered;
    private final java.util.function.Supplier<String> socialFeed;

    private volatile String cached = "";
    private volatile long cachedAt;

    /**
     * @param unanswered что-то вроде «you sent the last message in 3 chats» (пусто — нет)
     * @param socialFeed след лент: оттуда считается «сидела в сети»
     */
    public SelfObservation(RecentActivity activity,
                           java.util.function.Supplier<String> unanswered,
                           java.util.function.Supplier<String> socialFeed) {
        this.activity = activity;
        this.unanswered = unanswered;
        this.socialFeed = socialFeed;
    }

    /** Наблюдение о собственном дне; пусто — замечать нечего. */
    public String asPrompt() {
        long now = System.currentTimeMillis();
        String cachedNow = cached;
        if (now - cachedAt < REFRESH_MILLIS) {
            return cachedNow;
        }
        String fresh = observe();
        cached = fresh;
        cachedAt = now;
        return fresh;
    }

    private String observe() {
        List<String> facts = new ArrayList<>();
        try {
            long browsing = activity.countActions("camoufox_");
            if (browsing >= 5) {
                facts.add("you've used the browser a lot today (" + browsing + " recent actions)");
            }
            // Ввод в поле браузера ещё не означает отправку сообщения.
            long sent = activity.countActions("send_telegram_message:")
                    + activity.countActions("send_silent_message:");
            if (sent >= 15) {
                facts.add("you've sent at least " + sent + " messages today");
            }
        } catch (RuntimeException e) {
            log.debug("Свой день не посчитался: {}", e.getMessage());
        }
        try {
            String waiting = unanswered.get();
            if (waiting != null && !waiting.isBlank()) {
                facts.add(waiting);
            }
        } catch (RuntimeException ignored) {
            // неотвеченные могли не прочитаться
        }
        try {
            String feed = socialFeed.get();
            if (feed != null && !feed.isBlank()) {
                long lines = feed.lines().filter(line -> line.startsWith("- ")).count();
                if (lines >= 8) {
                    // SocialMemory не хранит даты: это «за последние дни»,
                    // а не «сегодня», иначе счётчик врал бы по утрам
                    facts.add("you've wandered through " + lines + " pages online lately");
                }
            }
        } catch (RuntimeException ignored) {
            // лента не посчиталась
        }
        if (facts.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("<about_your_day>\nThings you notice about your own day:\n");
        for (String fact : facts) {
            out.append("- ").append(fact).append('\n');
        }
        out.append("Just your own observations — what you do with them is up to you.\n</about_your_day>");
        return out.toString();
    }

    /** Для тестов: возраст кэша. */
    Duration age() {
        return Duration.ofMillis(System.currentTimeMillis() - cachedAt);
    }

    /** Для тестов и отладки. */
    Instant builtAt() {
        return Instant.ofEpochMilli(cachedAt);
    }
}
