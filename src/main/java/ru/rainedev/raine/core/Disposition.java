package ru.rainedev.raine.core;

import java.time.Clock;
import java.time.LocalTime;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Внутренняя погода: то, что у человека меняется само, без повода извне.
 * <p>
 * Энергия и настроение уже есть в {@link Mood}, но они описывают «сколько
 * сил», а не «в каком она расположении духа». Разница существенная: человек
 * может быть бодрым и при этом вредным, уставшим и при этом не тревожным,
 * или просто скучающим — и это видно в переписке сильнее, чем заряд энергии.
 * <p>
 * Четыре величины, каждая 0..1:
 * <ul>
 *   <li><b>каприз</b> — упрямство и «не хочу», иррациональное сопротивление.
 *       Растёт от усталости и от того, что её торопят, спадает от деятельности;</li>
 *   <li><b>скука</b> — пустота и желание хоть чем-то себя занять. Растёт в
 *       тишине, спадает, когда что-то происходит;</li>
 *   <li><b>стыд</b> — неловкость после своей ошибки. Появляется, когда она
 *       правит своё сообщение или удаляет его, и гаснет быстрее остальных;</li>
 *   <li><b>тревога</b> — беспокойство и поиск скрытого смысла. Выше ночью и
 *       когда ей не отвечают, ниже, когда ответили.</li>
 * </ul>
 * <p>
 * Как и остальное состояние, это факты для промпта, а не приказы: код
 * сообщает «сейчас тебе скучно», а что с этим делать — её решение. Ни одна
 * величина не блокирует действия: каприз не запрещает ответить, он делает
 * ответ суше.
 * <p>
 * Живёт в памяти процесса, как и {@link Mood}: после перезапуска внутренняя
 * погода начинается заново, и это честно — человек, поспавший и вернувшийся,
 * тоже не приносит с собой вчерашнюю раздражённость в том же виде.
 */
public final class Disposition {

    private static final Logger log = LoggerFactory.getLogger(Disposition.class);

    /** За сколько минут величина проходит половину пути к своему фону. */
    private static final long HALF_LIFE_MS = java.time.Duration.ofMinutes(25).toMillis();

    /** Ниже этого значения величина не упоминается вовсе: шум в промпте. */
    private static final double NOTICEABLE = 0.45;

    private static final int CAPRICE = 0;
    private static final int BOREDOM = 1;
    private static final int SHAME = 2;
    private static final int ANXIETY = 3;
    private static final int CHANNELS = 4;

    /**
     * Отклонение от собственного фона, а не абсолютное значение.
     * <p>
     * Так тело и время суток работают всегда: фон пересчитывается каждый
     * раз, а событие лишь сдвигает её от нормы и со временем отпускает
     * обратно. С абсолютным значением фон, снятый при старте, навсегда
     * перебивал бы любой текущий — голодная она оставалась бы спокойной,
     * а ночная тревога не приходила бы, если процесс запустили днём.
     */
    private final double[] offset = new double[CHANNELS];
    private final long[] touchedAt = new long[CHANNELS];

    private final RandomGenerator random;
    private final Clock clock;

    /**
     * Тело: голод и болезнь меняют расположение духа, как у человека.
     * Голодная раздражается на просьбы сильнее, больная — тревожнее.
     * Не final: подключается после конструктора, как и в LifeLoop.
     */
    private volatile Body body;

    public void body(Body body) {
        this.body = body;
    }

    public Disposition(RandomGenerator random) {
        this(random, Clock.systemDefaultZone());
    }

    Disposition(RandomGenerator random, Clock clock) {
        this.random = random;
        this.clock = clock;
        long now = clock.millis();
        for (int i = 0; i < CHANNELS; i++) {
            touchedAt[i] = now;
        }
    }

    /**
     * Фон, к которому величина возвращается сама.
     * <p>
     * Каприз растёт, когда мало сил: уставший человек раздражается на просьбы
     * сильнее, чем отдохнувший, и это не событие, а состояние. Тревоги по
     * часам больше нет: фон тревоги ровный, двигают её события (игнор,
     * болезнь), а не «3 часа ночи» по календарю.
     * Скука и стыд фона почти не имеют: это реакции, а не постоянный режим.
     */
    private static double baseline(int channel, int hour) {
        double energy = Mood.baseEnergy(hour);
        return switch (channel) {
            case CAPRICE -> 0.10 + (1.0 - energy) * 0.30;
            case BOREDOM -> 0.22;
            case SHAME -> 0.0;
            case ANXIETY -> 0.08;
            default -> 0.0;
        };
    }

    /**
     * Тот же фон плюс тело: голод и болезнь — не события, а состояние, которое
     * красит весь день. Голодная она раздражительнее, больная — тревожнее и
     * нетерпеливее. Это не приказ «будь злой», а тот же фон, что у уставшего.
     */
    private double baselineNow(int channel, int hour) {
        double base = baseline(channel, hour);
        Body current = body;
        if (current == null) {
            return base;
        }
        double hunger = current.hunger();
        boolean sick = current.sick();
        // Голод считается только по её собственному «я поела»: без этой
        // отметки Body.hunger() = 0, и ветка «догадки» с меньшим весом была
        // мёртвой. Не выдумываем голод из часа — как и обещает Body.
        double hungerWeight = 0.45;
        return switch (channel) {
            // голод становится заметен не сразу: до половины — просто фон
            case CAPRICE -> base + Math.max(0, hunger - 0.5) * hungerWeight + (sick ? 0.10 : 0);
            case ANXIETY -> base + (sick ? 0.15 : 0);
            case BOREDOM -> base + (sick ? 0.05 : 0);
            default -> base;
        };
    }

    /** Текущее значение: фон плюс ещё не рассеявшееся отклонение. */
    private synchronized double current(int channel) {
        long now = clock.millis();
        double base = baselineNow(channel, LocalTime.now(clock).getHour());
        double decayed = base + offset[channel]
                * Math.pow(0.5, Math.max(0, now - touchedAt[channel]) / (double) HALF_LIFE_MS);
        return Math.clamp(decayed, 0.0, 1.0);
    }

    private synchronized void shift(int channel, double delta) {
        long now = clock.millis();
        // сначала «досчитываем» до текущего момента, потом сдвигаем: иначе
        // два события подряд складывались бы с устаревшим значением
        double before = current(channel);
        double base = baselineNow(channel, LocalTime.now(clock).getHour());
        // отклонение от нормы: событие двигает её, а затухание ведёт обратно
        // именно к текущей норме, а не к той, что была при старте
        offset[channel] = Math.clamp(before + delta - base, -1.0, 1.0);
        touchedAt[channel] = now;
        log.debug("Внутренняя погода {}: {} -> {}",
                name(channel), String.format("%.2f", before),
                String.format("%.2f", current(channel)));
    }

    private static String name(int channel) {
        return switch (channel) {
            case CAPRICE -> "каприз";
            case BOREDOM -> "скука";
            case SHAME -> "стыд";
            default -> "тревога";
        };
    }

    /**
     * Момент прошёл в тишине: она ничего не делала. Скука растёт, каприз
     * тоже — безделье делает человека раздражительнее.
     */
    public void idle() {
        shift(BOREDOM, 0.10 + random.nextDouble() * 0.10);
        shift(CAPRICE, 0.02 + random.nextDouble() * 0.04);
    }

    /**
     * Момент прошёл в делах: скука спадает, каприз тоже — занятость
     * вытесняет «не хочу».
     */
    public void busy() {
        shift(BOREDOM, -0.22);
        shift(CAPRICE, -0.10);
        shift(SHAME, -0.05);
    }

    /**
     * Её поймали на ошибке или она сама её заметила: правка своего сообщения,
     * удаление отправленного не туда. Неловко, и это видно в следующем ответе.
     */
    public void embarrassed() {
        // нижняя граница выше NOTICEABLE: один ляп должен быть заметен всегда,
        // иначе половина правок проходила бы мимо промпта
        shift(SHAME, 0.50 + random.nextDouble() * 0.2);
    }

    /** Ей не ответили дольше, чем она ждала: в голове начинает свербить. */
    public void ignored() {
        shift(ANXIETY, 0.18 + random.nextDouble() * 0.12);
        shift(CAPRICE, 0.05);
    }

    /** Ответили — тревога отпускает. */
    public void answered() {
        shift(ANXIETY, -0.30);
    }

    /** Её торопят, дёргают или перебивают: упрямство растёт. */
    public void pushed() {
        shift(CAPRICE, 0.18 + random.nextDouble() * 0.12);
    }

    /** Стыд прошёл: она извинилась или просто переключилась. */
    public void recovered() {
        shift(SHAME, -0.5);
    }

    /** Для панели и тестов: текущее значение каприза. */
    public double caprice() {
        return current(CAPRICE);
    }

    /**
     * Скучно ли ей настолько, что это уже тянет куда-то пойти.
     * <p>
     * Тот же порог заметности, что у промпта и панели: ниже него скука — фон,
     * и повод «пойди посмотри, что там у людей» был бы навязчивым. Выше —
     * именно то состояние, в котором человек сам открывает мессенджер без
     * причины. Спрашивают из InnerLife: там рождается порыв.
     */
    public boolean bored() {
        return current(BOREDOM) >= NOTICEABLE;
    }

    /**
     * Одно слово для панели: самое заметное из четырёх. Пусто — внутри ровно.
     * Нужно, чтобы было видно, почему ответ вышел сухим или коротким.
     */
    public String label() {
        double[] values = {current(CAPRICE), current(BOREDOM), current(SHAME), current(ANXIETY)};
        String[] names = {"капризничает", "скучно", "неловко", "тревожно"};
        int best = -1;
        for (int i = 0; i < values.length; i++) {
            if (values[i] >= NOTICEABLE && (best < 0 || values[i] > values[best])) {
                best = i;
            }
        }
        return best < 0 ? "" : names[best];
    }

    public double boredom() {
        return current(BOREDOM);
    }

    public double shame() {
        return current(SHAME);
    }

    public double anxiety() {
        return current(ANXIETY);
    }

    /**
     * Блок для контекста. Только то, что заметно: перечислять «каприз 0.31,
     * скука 0.28» — это отчёт, а не состояние. Пустая строка — внутри ровно,
     * и тогда промпт не засоряется.
     */
    public String asPromptSuffix() {
        double caprice = current(CAPRICE);
        double boredom = current(BOREDOM);
        double shame = current(SHAME);
        double anxiety = current(ANXIETY);
        if (caprice < NOTICEABLE && boredom < NOTICEABLE
                && shame < NOTICEABLE && anxiety < NOTICEABLE) {
            return "";
        }
        StringBuilder out = new StringBuilder("<inside_you>\nRight now, underneath everything:\n");
        if (caprice >= NOTICEABLE) {
            out.append(caprice >= 0.75
                    ? "- You're irritable and running short on patience.\n"
                    : "- You're a little irritable. Things "
                            + "get on your nerves more easily than usual.\n");
        }
        if (boredom >= NOTICEABLE) {
            out.append(boredom >= 0.75
                    ? "- You're bored and restless.\n"
                    : "- You're a little bored.\n");
        }
        if (shame >= NOTICEABLE) {
            out.append("- You're still a bit embarrassed about that slip.\n");
        }
        if (anxiety >= NOTICEABLE) {
            out.append(anxiety >= 0.75
                    ? "- The worry is hard to shake.\n"
                    : "- There's a low background worry.\n");
        }
        out.append("These feelings can colour the exchange. Let the person and what happened lead the reply.\n</inside_you>\n");
        return out.toString();
    }
}
