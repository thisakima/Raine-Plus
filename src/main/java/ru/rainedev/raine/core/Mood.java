package ru.rainedev.raine.core;

import java.util.concurrent.atomic.AtomicReference;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Состояние: энергия и настроение как накопленные последствия её жизни:
 * сон по её собственному плану, бодрствование, деятельность, события.
 * <p>
 * Никакой таблицы по часу здесь больше нет: энергия не падает только
 * потому, что «сейчас 3 часа ночи» по расписанию. Она падает от того,
 * что она реально не спала, долго бодрствовала и много делала — и
 * восстанавливается сном по её решению. Состояние влияет на то, как ОНА
 * сама решает писать: код только сообщает факты, слова выбирает модель.
 * <p>
 * Настроение не навязывается жёстко: это подсказка, а не команда. Модель
 * может решить иначе, если контекст разговора того требует.
 */
public final class Mood {

    private static final Logger log = LoggerFactory.getLogger(Mood.class);

    /**
     * Стартовый фон энергии (0..1). Больше не таблица по часу: энергия —
     * следствие сна, бодрствования и деятельности, а не времени на часах.
     * Совместимость: аргумент часа игнорируется, тесты на «ночью ниже»
     * переписаны на последствия сна.
     */
    static double baseEnergy(int hour) {
        return 0.65;
    }

    /** Средний темп расхода сил при бодрствовании: за час без сна энергия
     *  проседает примерно сюда — накопленное, а не мгновенный прыжок по часу.
     *  Величина — время, поэтому long: миллисекунды в часе. */
    private static final long WAKE_DRAIN_PER_HOUR_MS = java.time.Duration.ofMinutes(60).toMillis();

    private final RandomGenerator random;

    /**
     * Часы: энергия зависит от часа суток, и тестам нужен способ его выбрать.
     * Раньше Mood брал LocalTime.now() прямо из системных часов, и любой тест
     * на недосып зависел от того, когда его запустили: ночью база и так у
     * нижней границы, и «стало хуже на 0.2» доказать было нельзя.
     */
    private final java.time.Clock clock;

    /** Небольшой дрейф энергии, чтобы не было одинаково каждый день. */
    private static final double DRIFT_HALF_LIFE_MS = java.time.Duration.ofMinutes(30).toMillis();
    private double drift;
    private long driftAt;

    /**
     * Долг сна — отдельно от дрейфа, потому что живёт он не час, а дни.
     * <p>
     * Раньше недосып складывался в тот же {@code drift}, у которого период
     * полураспада полчаса: к обеду от «всю ночь не спала» не оставалось
     * ничего, и обещание «недосып красит весь день» было неправдой. Человек
     * же после плохой ночи вялый до вечера, а если недосыпает неделю —
     * разбитый и раздражительный всё это время. Поэтому у долга свой,
     * медленный распад, и выспаться за одну ночь его можно погасить лишь
     * частично.
     */
    private static final double DEBT_HALF_LIFE_MS = java.time.Duration.ofHours(14).toMillis();
    /** Больше этого недосып не копится: иначе одна бессонная неделя гасила бы энергию в ноль. */
    private static final double MAX_DEBT = 0.45;
    private double sleepDebt;
    private long sleepDebtAt;

    private double debtAt(long now) {
        return sleepDebt * Math.pow(0.5, Math.max(0, now - sleepDebtAt) / DEBT_HALF_LIFE_MS);
    }

    /**
     * Долг сна на сейчас, посчитанный под монитором.
     * <p>
     * {@link #debtAt} читает два не-volatile поля: {@code double} без volatile
     * может быть прочитан наполовину (запись 64-битного значения не атомарна),
     * и тогда долг на миг оказывался мусором — вплоть до отрицательного или
     * огромного. Читатели промпта идут с другого потока, чем события.
     */
    private synchronized double currentDebt() {
        return debtAt(clock.millis());
    }

    /** Последнее изменение настроения и его значение. */
    private final AtomicReference<Shift> shift;

    private record Shift(String label, long atMillis) {}

    public Mood(RandomGenerator random) {
        this(random, java.time.Clock.systemDefaultZone());
    }

    /** Часы задаются снаружи: тесты не должны зависеть от часа запуска. */
    Mood(RandomGenerator random, java.time.Clock clock) {
        this.random = random;
        this.clock = clock;
        long now = clock.millis();
        this.driftAt = now;
        this.sleepDebtAt = now;
        this.awakeSince = now;
        this.shift = new AtomicReference<>(new Shift("", now));
        // дрейф дня: фон настроения, а не таблица по часу
        this.drift = (random.nextDouble() - 0.5) * 0.12;
    }

    /** Откуда считается бодрствование: старт процесса или конец последнего сна. */
    private long awakeSince;

    /**
     * Текущая энергия 0..1: фон минус накопленное бодрствование, плюс
     * дрейф событий, минус долг сна. Часы суток энергию не двигают —
     * двигают сон, его отсутствие и деятельность.
     */
    public synchronized double energy() {
        long now = clock.millis();
        double base = baseEnergy(0);
        return Math.clamp(base + driftAt(now) - debtAt(now) - awakeDrain(now), 0.05, 1.0);
    }

    /** Проседание от непрерывного бодрствования: ~0.06 за час, потолок 0.45. */
    private double awakeDrain(long now) {
        long awakeMs = Math.max(0, now - awakeSince);
        double hours = awakeMs / (double) WAKE_DRAIN_PER_HOUR_MS;
        return Math.min(0.45, hours * 0.06);
    }

    private double driftAt(long now) {
        return drift * Math.pow(0.5, Math.max(0, now - driftAt) / DRIFT_HALF_LIFE_MS);
    }

    /**
     * Событие, которое сдвигает настроение. Метка — короткое описание
     * для модели, она сама решит, как это отразить в тексте.
     */
    public synchronized void event(String label, double energyDelta) {
        long now = clock.millis();
        drift = Math.clamp(driftAt(now) + energyDelta, -0.3, 0.3);
        driftAt = now;
        shift.set(new Shift(label, now));
    }

    /** Сообщение от близкого человека слегка бодрит. */
    public void closeFriendWrote() {
        event("тебе написал близкий человек", 0.05);
    }

    /** Долгая активность утомляет. */
    public void longConversation() {
        event("ты долго переписываешься", -0.03);
    }

    /**
     * Усталость от деятельности: любой момент с реальными действиями стоит
     * сил, как у человека. Час в браузере или длинный разговор — и она
     * притомилась, независимо от того, что это было.
     */
    public void activitySpent(String what) {
        event(what == null || what.isBlank() ? "ты порядком занята" : what, -0.02);
    }

    /**
     * Результат ночного сна. Человек выспался или нет — и это красит весь
     * день: легла позже плана (или вообще не спала) — вялая, выспалась — бодрая.
     *
     * @param sleptMinutes сколько реально проспала; 0 — не спала вовсе
     * @param plannedMinutes сколько по её собственному плану ночи
     */
    public void sleptFor(long sleptMinutes, long plannedMinutes) {
        // сон сбрасывает счётчик бодрствования в любом случае: дальше
        // энергия проседает уже от нового бодрствования, а не от прошлого
        synchronized (this) {
            awakeSince = clock.millis();
        }
        if (plannedMinutes <= 0 || sleptMinutes >= plannedMinutes) {
            // выспалась или не было плана — без штрафа, лёгкий бонус за длинный сон.
            // Долг сна частично гасится: одна хорошая ночь не отменяет неделю
            // недосыпа, но заметно легчает
            if (sleptMinutes > 420) {
                event("хорошо выспалась", 0.05);
                payBackSleep(0.08);
            }
            return;
        }
        long missed = Math.min(480, plannedMinutes - sleptMinutes);
        // недосып бьёт по всему дню: час недосыпа заметен, вся ночь без сна — сильно
        double penalty = Math.min(0.25, 0.02 * (missed / 60.0) + (sleptMinutes == 0 ? 0.1 : 0));
        if (penalty >= 0.02) {
            // в долг, а не в дрейф: дрейф рассасывается за час, а недосып
            // чувствуется весь день и дольше
            addSleepDebt(penalty);
            event("недосып: спала меньше, чем планировала", -penalty * 0.4);
        }
    }

    /** Долг сна вырос; старый долг перед этим досчитывается до текущего момента. */
    private synchronized void addSleepDebt(double amount) {
        long now = clock.millis();
        sleepDebt = Math.clamp(debtAt(now) + amount, 0, MAX_DEBT);
        sleepDebtAt = now;
    }

    /** Выспалась: часть долга уходит. */
    private synchronized void payBackSleep(double amount) {
        long now = clock.millis();
        sleepDebt = Math.clamp(debtAt(now) - amount, 0, MAX_DEBT);
        sleepDebtAt = now;
    }

    /**
     * Подсказка для промпта. Код описывает СОСТОЯНИЕ фактами, а не
     * предписывает конкретные слова — модель сама решает, как это
     * выразить (или вообще проигнорировать, если разговор важнее).
     */
    public String asPromptSuffix() {
        double e = energy();
        String level;
        if (e < 0.2) level = "very low";
        else if (e < 0.4) level = "low";
        else if (e < 0.6) level = "medium-low";
        else if (e < 0.8) level = "medium";
        else level = "high";

        StringBuilder out = new StringBuilder("<your_state>\n");
        out.append("Energy: ").append(level).append(".\n");
        // долг сна не забывается за час, как событие: он висит на ней днями
        double debt = currentDebt();
        if (debt >= 0.18) {
            out.append(debt >= 0.32
                    ? "You've been running on too little sleep for days. It sits behind everything: "
                            + "shorter fuse, slower thoughts, wanting to lie down.\n"
                    : "You're carrying some sleep debt from the last nights. It makes the day feel heavier.\n");
        }

        Shift s = shift.get();
        long minutesAgo = Math.max(0, (clock.millis() - s.atMillis()) / 60_000);
        if (!s.label().isEmpty() && minutesAgo < 60) {
            out.append("Recent: ").append(s.label())
                    .append(" (").append(minutesAgo).append(" min ago). ");
            out.append("It may still color your mood, or you may have moved on.\n");
        }
        out.append("</your_state>\n");
        return out.toString();
    }

    /**
     * Множитель скорости печати: уставшая печатает медленнее, бодрая — быстрее.
     * Живой человек не печатает всегда с одной скоростью.
     */
    public double typingSpeedFactor() {
        double e = energy();
        // от 0.7 (сонная) до 1.25 (бодрая)
        return 0.7 + (e - 0.1) * 0.6;
    }
}
