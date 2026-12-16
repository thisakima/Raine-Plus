package ru.rainedev.raine.tools;

import ru.rainedev.raine.core.Surroundings;
import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * Пауза между сообщениями, соразмерная длине текста, состоянию и месту,
 * которое сообщила сама модель.
 * <p>
 * Скорость печати зависит от её фактического состояния (усталость из Mood)
 * и места из её сцены (на паре медленнее, в транспорте — одной рукой).
 * Часы суток скорость больше не двигают: «ночь» сама по себе не замедляет —
 * замедляет недосып и бодрствование.
 * <p>
 * Пауза нужна и для первой реплики: иначе отправка сразу же сбрасывает
 * индикатор набора, и клиент собеседника не успевает его показать.
 */
public final class TypingRhythm {

    /**
     * Слов в минуту — привычная мера скорости печати. Слово считается за пять
     * знаков, то есть выходит около десяти знаков в секунду: бойко, но
     * по-человечески.
     */
    private static final int BASE_MIN_WORDS_PER_MINUTE = 120;
    private static final int BASE_MAX_WORDS_PER_MINUTE = 150;

    private static final int CHARS_PER_WORD = 5;

    private static final Duration MIN_DELAY = Duration.ofMillis(600);
    private static final Duration MAX_DELAY = Duration.ofSeconds(6);

    private final RandomGenerator random;

    /**
     * Контекст окружения для адаптации скорости печати.
     */
    private final Surroundings surroundings;

    /**
     * Множитель состояния (настроение, усталость): приходит снаружи из Mood.
     * <p>
     * Раньше он подменял собой ВЕСЬ множитель контекста, и место со временем
     * суток переставали влиять на скорость печати вовсе: на паре она печатала
     * с той же скоростью, что вечером за ноутбуком. Теперь два множителя
     * перемножаются: контекст — где и когда, состояние — сколько сил.
     */
    private java.util.function.DoubleSupplier stateFactor = () -> 1.0;

    /**
     * Множитель контекста: только её собственная сцена, без часов.
     * - На учёбе (из сцены): 0.2-0.5 (медленно, под партой)
     * - В транспорте: 0.5-0.8
     * - Иначе (в т.ч. без сцены): 1.0 — нейтрально, решает состояние
     */
    private java.util.function.DoubleSupplier contextFactor;

    private void initSpeedFactor() {
        this.contextFactor = () -> {
            if (surroundings == null) {
                return 1.0;
            }
            Surroundings.LocationActivity loc = surroundings.currentLocationActivity();
            if (loc.isCollege()) {
                return 0.2 + random.nextDouble() * 0.3; // 0.2-0.5
            }
            if (loc.isTransit()) {
                return 0.5 + random.nextDouble() * 0.3; // 0.5-0.8
            }
            return 1.0;
        };
    }

    public TypingRhythm(RandomGenerator random, Surroundings surroundings) {
        this.random = random;
        this.surroundings = surroundings;
        initSpeedFactor();
    }

    public TypingRhythm(RandomGenerator random) {
        this.random = random;
        this.surroundings = null;
        initSpeedFactor();
    }

    /** Множитель состояния: устала — медленнее, бодрая — быстрее. */
    public void speedFactor(java.util.function.DoubleSupplier factor) {
        this.stateFactor = factor == null ? () -> 1.0 : factor;
    }

    /** Итоговый множитель: место умножается на состояние (часы убраны). */
    double factor() {
        double context = contextFactor == null ? 1.0 : contextFactor.getAsDouble();
        double state = stateFactor == null ? 1.0 : stateFactor.getAsDouble();
        return Math.clamp(context * state, 0.1, 2.0);
    }

    /** Для тестов и отладки: подменить контекст (место) без Surroundings. */
    void contextFactor(java.util.function.DoubleSupplier factor) {
        this.contextFactor = factor == null ? () -> 1.0 : factor;
    }

    /**
     * @return сколько ждать перед отправкой сообщения такой длины.
     * Живая печать не масштабируется линейно: короткие реплики — почти
     * сразу (0.3-1.5 с), длинные — с разбросом и длинным хвостом
     * (задумалась, отвлеклась, вернулась). Раньше delayFor был чистой
     * пропорцией от длины — робот печатает ровно, человек нет.
     */
    public Duration delayFor(int messageLength) {
        // короткая реплика: быстро, но не мгновенно
        if (messageLength <= 12) {
            return Duration.ofMillis(300 + random.nextInt(1200));
        }
        int wordsPerMinute = BASE_MIN_WORDS_PER_MINUTE
                + random.nextInt(BASE_MAX_WORDS_PER_MINUTE - BASE_MIN_WORDS_PER_MINUTE + 1);
        // множители приходят снаружи (настроение, окружение) и могут оказаться
        // нулевыми или отрицательными: тогда скорость не менялась вовсе, а
        // слишком малый давал паузу в MAX_DELAY на каждое слово — разговор
        // растягивался на минуты. Держим в разумных пределах.
        wordsPerMinute = (int) Math.round(wordsPerMinute * factor());
        double charsPerMinute = (double) Math.max(20, wordsPerMinute) * CHARS_PER_WORD;
        Duration delay = Duration.ofMillis(Math.round((messageLength + 1) * 60_000.0 / charsPerMinute));
        // разброс + редкий длинный хвост: отвлеклась на пару секунд.
        // Хвост не для коротких реплик: 20 знаков за 6 с — уже не печать,
        // а зависание; хвост только от ~40 знаков и вверх
        double jitter = 0.75 + random.nextDouble() * 0.5;
        long ms = Math.round(delay.toMillis() * jitter);
        if (messageLength >= 40 && random.nextDouble() < 0.08) {
            ms += 2000 + random.nextInt(4000);
        }
        if (ms < MIN_DELAY.toMillis()) return MIN_DELAY;
        return Duration.ofMillis(Math.min(ms, MAX_DELAY.toMillis()));
    }

    /** TypingIndicator refreshes the action while this delay is in progress. */
    public void sleepBefore(int messageLength) {
        try {
            Thread.sleep(delayFor(messageLength));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Typing was interrupted; no message was submitted.", e);
        }
    }

    /**
     * Вероятность опечатки в этом сообщении. Тот же сигнал, что и скорость:
     * вечером за ноутбуком — почти никогда, ночью или под партой — заметно
     * чаще. Это не правка смысла, а промах пальца.
     */
    public double typoRate() {
        double factor = factor();
        // 1.3 (вечер дома) → ~3%; 0.2 (ночь/пара) → ~12%. Пол никогда не
        // ноль: живой палец промахивается и за ноутбуком, просто реже —
        // а безупречный текст каждый раз и выдаёт машину
        double base = 0.03 + 0.10 * (1.0 - Math.min(1.0, factor / 1.4));
        return Math.clamp(base, 0.0, 0.15);
    }
}
