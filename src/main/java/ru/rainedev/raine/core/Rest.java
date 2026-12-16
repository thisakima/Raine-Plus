package ru.rainedev.raine.core;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Уходит в офлайн, как человек, у которого своя жизнь.
 * <p>
 * Смысл не в экономии: непрерывная доступность выдаёт программу. Живой
 * собеседник иногда отходит, и сообщения за это время накапливаются, а потом
 * читаются разом. Сообщение от человека будит — как звонок посреди дня.
 */
public class Rest {

    private static final Logger log = LoggerFactory.getLogger(Rest.class);

    /** Шаг проверки пробуждения — реагировать надо быстро, а не досыпать час. */
    private static final Duration TICK = Duration.ofSeconds(1);

    private NightSleep night;

    /**
     * Чем заняться ночью. Получает отведённое время и признак пробуждения.
     * <p>
     * Именно ночью, а не в любую отлучку: пересмотр памяти необратимо
     * переписывает накопленное, и запускать его на пятнадцатиминутной
     * передышке среди дня — значит перекраивать дневник по нескольку раз
     * в сутки.
     */
    private volatile java.util.function.BiConsumer<Duration, java.util.function.BooleanSupplier> duringNight = (d, w) -> { };

    /** Уснула или проснулась — по этому меняется статус «в сети». */
    private java.util.function.Consumer<Boolean> onStateChange = resting -> { };
    /** Сколько проспала (мин) — для Mood: недосып красит весь день. */
    private java.util.function.Consumer<Long> onSlept = minutes -> { };

    /**
     * Сколько минут она собиралась проспать в последний ночной сон.
     * <p>
     * Снимается в момент засыпания, а не после пробуждения: к утру
     * {@link NightSleep} уже планирует следующую ночь, и сравнение «спала
     * столько-то из запланированных» шло бы с чужим планом. Раньше этот
     * снимок делал RaineApp внутри duringNight, а тот запускается только
     * при ночном пересмотре памяти — при выключенной консолидации или
     * повторном сне той же ночью план терялся, и недосып не считался вовсе.
     */
    private volatile Duration planned = Duration.ZERO;

    /** Сколько собиралась проспать в последний ночной сон (целые минуты). */
    public long plannedMinutes() {
        return planned.toMinutes();
    }

    /** То же с точностью до миллисекунд — так план не теряется на коротком сне. */
    public Duration plannedDuration() {
        return planned;
    }

    private final AtomicBoolean awoken = new AtomicBoolean();
    private final AtomicBoolean asleep = new AtomicBoolean();
    private volatile boolean resting;
    /** Идёт именно ночной сон: сообщение от человека его не прерывает.
     *  Ночью накопившееся читается после планового подъёма — так обещает
     *  документация {@link NightSleep}. Будят её только сама (#wake_up),
     *  звонок и остановка приложения. */
    private volatile boolean nightSleepGoing;

    /** Пора закрываться: спать больше незачем, и досыпать тем более. */
    private volatile boolean stopping;
    /** Пометка «эта ночь уже пересмотрена». Доступ только под {@link #consolidationGuard}:
     *  ночной сон может начаться с двух потоков разом (жизненный цикл и кнопка
     *  панели), а пересмотр памяти необратим — двойной запуск переписал бы
     *  дневник дважды за одну ночь. */
    private java.time.LocalDateTime consolidatedNight;
    private final Object consolidationGuard = new Object();
    /** Маркер ночи на диске: после рестарта тем же вечером память не
     *  переписывается второй раз. null — тесты/CLI без файла. */
    private final java.nio.file.Path consolidationMarker;

    /** @return true, если этой ночи пересмотр ещё не делали и он теперь наш.
     *  Ключ — её запланированный отбой; без плана ночной сон всё равно
     *  консолидируется один раз за календарную ночь по дате засыпания. */
    private boolean claimConsolidation(java.time.LocalDateTime bedtimeKey) {
        synchronized (consolidationGuard) {
            if (java.util.Objects.equals(consolidatedNight, bedtimeKey)) {
                return false;
            }
            if (consolidationMarker != null) {
                try {
                    if (java.nio.file.Files.exists(consolidationMarker)) {
                        String saved = java.nio.file.Files.readString(
                                consolidationMarker, java.nio.charset.StandardCharsets.UTF_8).strip();
                        if (!saved.isEmpty()) {
                            consolidatedNight = java.time.LocalDateTime.parse(saved);
                        }
                    }
                } catch (java.io.IOException | RuntimeException unreadable) {
                    log.warn("Маркер ночного пересмотра не прочитан: {}", unreadable.getMessage());
                }
            }
            if (java.util.Objects.equals(consolidatedNight, bedtimeKey)) {
                return false;
            }
            consolidatedNight = bedtimeKey;
            if (consolidationMarker != null) {
                try {
                    ru.rainedev.raine.storage.AtomicFiles.writeString(
                            consolidationMarker, bedtimeKey.toString());
                } catch (java.io.IOException notSaved) {
                    // сама ночь уже наша; после рестарта пересмотр повторится —
                    // лучше предупредить, чем молча терять защиту
                    log.warn("Маркер ночного пересмотра не сохранён: {}", notSaved.getMessage());
                }
            }
            return true;
        }
    }

    /** Совместимость со старыми вызовами: генератор больше не нужен —
     *  случайных отлучек по жребию больше нет, отдых только по её решению. */
    public Rest(RandomGenerator random) {
        this(random, null);
    }

    public Rest() {
        this(null, null);
    }

    /**
     * @param consolidationMarker файл, в котором запоминается уже пересмотренная
     *                            ночь; null — не запоминать (тесты, CLI)
     */
    public Rest(RandomGenerator random, java.nio.file.Path consolidationMarker) {
        this.consolidationMarker = consolidationMarker;
    }

    /** Кому сообщать итог сна (сколько проспала) — Mood за недосып/выспанность. */
    public void onSlept(java.util.function.Consumer<Long> listener) {
        this.onSlept = listener;
    }

    /** Сообщает, сколько реально проспала (мин); только для ночного сна. */
    private void reportSlept(long startNanos, boolean night) {
        if (!night || onSlept == null) {
            return;
        }
        // монотонные часы: перевод часов или DST не должен превращать сон
        // в ноль минут (и наоборот — в лишний час недосыпа)
        long minutes = Math.max(0, Duration.ofNanos(System.nanoTime() - startNanos).toMinutes());
        try {
            onSlept.accept(minutes);
        } catch (RuntimeException e) {
            log.debug("Слушатель сна не справился: {}", e.getMessage());
        }
    }

    /** Ночь: спит подолгу и в предсказуемое время, в отличие от дневных отлучек. */
    public void night(NightSleep night) {
        this.night = night;
    }

    /** Ночное расписание, если оно есть: по нему она решает, когда ложиться. */
    public NightSleep night() {
        return night;
    }

    /** Сколько осталось до запланированного подъёма — если сейчас её ночь. */
    public java.util.Optional<java.time.Duration> untilPlannedWake() {
        return night == null ? java.util.Optional.empty() : night.untilMorning();
    }

    /**
     * Она сама назначает себе ночь: лечь и встать в выбранное время.
     * Решение запоминается в самом расписании и переживает перезапуск.
     */
    public String planNight(java.time.LocalDateTime bedtime, java.time.LocalDateTime wake) {
        if (night == null) {
            return "Night sleep isn't set up right now.";
        }
        if (bedtime == null || wake == null || !wake.isAfter(bedtime)) {
            return "The time to wake must come after the time to fall asleep.";
        }
        night.planFrom(bedtime, wake);
        return "Tonight: bed at " + bedtime.toLocalTime() + ", up at " + wake.toLocalTime() + ".";
    }

    public void duringNight(java.util.function.BiConsumer<Duration, java.util.function.BooleanSupplier> action) {
        this.duringNight = action;
    }

    public void onStateChange(java.util.function.Consumer<Boolean> action) {
        this.onStateChange = action;
    }

    public boolean isResting() {
        return resting;
    }

    /** Зовётся из другого потока, когда пришло сообщение от человека.
     *  Ночью (настоящий ночной сон) сообщение не будит: она прочитает его
     *  утром, после планового подъёма. */
    public void wakeUp() {
        if (resting && nightSleepGoing) {
            // ночью будит только она сама (#wake_up), звонок или остановка:
            // сообщение дождётся утра, как у спящего человека
            log.debug("Сообщение пришло ночью — не будлю, прочитает после подъёма");
            return;
        }
        wakeUpNow();
    }

    /** Будить без условий: явная кнопка оператора, звонок, остановка. */
    public void wakeUpNow() {
        if (resting) {
            log.info("Просыпаюсь раньше времени");
        }
        // Флаг ставится всегда, даже пока она бодрствует: если сообщение
        // пришло за секунду до #rest, уходить спать с непрочитанным нельзя.
        // Дальше решает WAKE_FRESH_MS — флаг от сообщения десятиминутной
        // давности следующий отдых уже не отменяет.
        awokenAt = System.currentTimeMillis();
        awoken.set(true);
    }

    /** Будилка «протухла»: сообщение было давно и к этому сну не относится. */
    private static final long WAKE_FRESH_MS = 10_000L;
    private volatile long awokenAt;

    /**
     * Проснуться самой, посреди сна — например, ночью, потому что не спится.
     * То же, что зовёт сообщение, но по её решению: цикл сна увидит флаг
     * и вернёт управление ей, а не будет держать до утра.
     */
    public String wakeUpByChoice() {
        if (!resting) {
            return "You're already awake.";
        }
        log.info("Решила проснуться сама");
        awoken.set(true);
        return "You're waking up now.";
    }

    /** Работа заканчивается: прекратить отдых и больше в него не уходить. */
    public void stop() {
        stopping = true;
    }

    /**
     * Чем закончился отдых: действительно ли она ушла и сколько пробыла.
     *
     * @param rested  false, если уйти не удалось (например, её только что позвали)
     * @param minutes сколько минут она реально была в офлайне
     */
    public record Outcome(boolean rested, long minutes) {}

    /**
     * Уходит в офлайн по собственному решению модели, а не по таймеру.
     * Блокирует поток жизни на указанное время, как настоящий сон.
     *
     * @param night true — ночной сон: во время него пересматривается память
     */
    public Outcome restFor(Duration duration, boolean night) {
        return restFor(duration, night, night);
    }

    /**
     * То же, но «ночь» и «пересмотр памяти» разделены.
     * <p>
     * Сон из панели («спать до утра») — это ночь по смыслу: сообщения не будят,
     * план ночи фиксируется, недосып считается. Но пересмотр памяти из него
     * запускать нельзя: панель спит на своём потоке, а цикл жизни продолжает
     * жить, и два пересмотра писали бы дневник одновременно.
     *
     * @param night        ночной сон: сообщения не будят, план и недосып считаются
     * @param consolidate  запускать пересмотр памяти во сне
     */
    public Outcome restFor(Duration duration, boolean night, boolean consolidate) {
        long startedAt = System.nanoTime();
        // остановка приложения — не «успешно отдохнула»: потребители исхода
        // не должны считать это состоявшимся отдыхом. Проверяем stopping и
        // после sleep(): сигнал мог прийти уже внутри сна.
        boolean rested = !stopping && sleep(duration, "по своей воле", night, consolidate);
        if (stopping) rested = false;
        long minutes = Math.max(0, Duration.ofNanos(System.nanoTime() - startedAt).toMinutes());
        return new Outcome(rested, minutes);
    }

    /**
     * Никакого автоматического сна больше нет: ни расписания по часам,
     * ни случайных дневных отлучек по жребию. Отдых — только её решение
     * через {@code #rest}; она сама чувствует усталость (тело, энергия,
     * ночь) и сама уходит. Метод оставлен пустым ради совместимости
     * вызова в NotificationLoop: цикл по-прежнему спрашивает, но ответ
     * всегда «нет» — решение принимает модель, а не монета и не часы.
     */
    public void maybeRest() {
        // намеренно пусто: сон только по #rest / #plan_night + #rest
    }

    /** @return true, если она действительно ушла в офлайн, а не осталась на месте */
    private boolean sleep(Duration duration, String reason, boolean night) {
        return sleep(duration, reason, night, night);
    }

    private boolean sleep(Duration duration, String reason, boolean night, boolean consolidate) {
        if (duration.isNegative() || duration.isZero()) {
            return false;
        }
        // второй сон поверх идущего не начинаем: иначе два сна делили бы один
        // флаг пробуждения (один вызов будил бы оба), а закончившийся раньше
        // гасил бы «спит», пока второй ещё дремлет.
        // Захват ДО проверки будилки: повторный вызов не должен потреблять
        // флаг, выставленный wakeUp() для настоящего сна, — иначе сообщение
        // не разбудило бы её до конца дрёмы
        if (!asleep.compareAndSet(false, true)) {
            log.info("Не ухожу {}: отдых уже идёт", reason);
            return false;
        }
        if (awoken.getAndSet(false)) {
            // её только что позвали — не время уходить. Сбросить флаг молча нельзя:
            // сообщение оказалось бы потеряно, и она ушла бы спать
            // с непрочитанным. Но только если позвали ДЕЙСТВИТЕЛЬНО только что:
            // флаг, оставшийся от сообщения полчаса назад, отменял бы отдых
            // без причины
            long age = System.currentTimeMillis() - awokenAt;
            if (age <= WAKE_FRESH_MS) {
                asleep.set(false);
                return false;
            }
        }
        try {
            log.info("Ухожу {} — на {} мин", reason, duration.toMinutes());

            long deadline = System.nanoTime() + duration.toNanos();
            long startNanos = System.nanoTime();
            // план ночи фиксируется здесь, до любых пересчётов расписания
            if (night) {
                planned = duration;
            }
            try {
                // порядок важен: wakeUp() смотрит на пару (resting, nightSleepGoing).
                // Пока nightSleepGoing не выставлен, «отдых идёт» уже виден, и
                // сообщение в этом окне прервало бы ночной сон. Пишем ночь
                // первой: увидев resting=true, читатель обязан увидеть и её.
                nightSleepGoing = night;
                resting = true;
                onStateChange.accept(true);
                // ночной сон — не простой: память в это время пересматривается.
                // Дневная передышка на это не годится, она слишком коротка и часта.
                // consolidate отделён от night: сон из панели — ночь по смыслу
                // (сообщения не будят), но пересмотр памяти запускает только
                // её собственный #rest, иначе дневник писали бы два потока.
                // Ключ дедупликации — её план, если он есть; иначе дата
                // засыпания: один пересмотр за календарную ночь в любом случае.
                if (consolidate) {
                    // Ключ — сама ночь, а не bedtime из плана: план не истекает,
                    // и после первой ночи старый bedtime навсегда блокировал
                    // пересмотр памяти (и сны, и уборку) для всех следующих
                    // ночей без нового #plan_night. Ночь после полуночи
                    // принадлежит вчерашнему вечеру — та же граница, что в
                    // NightSleep.nightOf.
                    java.time.LocalDateTime now = java.time.LocalDateTime.now();
                    java.time.LocalDate nightDate = now.getHour() < 12
                            ? now.toLocalDate().minusDays(1) : now.toLocalDate();
                    java.time.LocalDateTime key = nightDate.atStartOfDay();
                    if (claimConsolidation(key)) {
                        duringNight.accept(duration, () -> awoken.get() || stopping);
                    }
                }
                while (System.nanoTime() < deadline) {
                    if (awoken.get()) {
                        log.info("Вернулась раньше — меня позвали");
                        reportSlept(startNanos, night);
                        return true;
                    }
                    if (stopping) {
                        log.info("Просыпаюсь: пора закрываться");
                        reportSlept(startNanos, night);
                        return true;
                    }
                    long remaining = deadline - System.nanoTime();
                    if (remaining > 0) Thread.sleep(Duration.ofNanos(Math.min(TICK.toNanos(), remaining)));
                }
                log.info("Вернулась");
                reportSlept(startNanos, night);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // прервали не остановкой (например, чужой shutdown): сон всё
                // равно состоялся, и настроение должно узнать его длительность
                reportSlept(startNanos, night);
            } finally {
                resting = false;
                nightSleepGoing = false;
                onStateChange.accept(false);
            }
            return true;
        } finally {
            asleep.set(false);
        }
    }
}
