package ru.rainedev.raine.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Тело: голод, сонливость, болезнь, затёкшие мышцы.
 * <p>
 * До этого «голодна» выводилась из часа — в час дня она «голодна»,
 * даже если только что поела. Настоящее тело — состояние, которое
 * меняется событиями: поела — голод спал, не спала ночью — весь день
 * разбита, заболела — болит два дня.
 * <p>
 * Она сообщает о теле сама (#body: «поела», «голова болит», «заболела»),
 * код хранит и сообщает фактом. Ничего не приказывает.
 */
public final class Body {

    private static final Logger log = LoggerFactory.getLogger(Body.class);

    /** Голод растёт с последнего приёма пищи: полный цикл — ~5 часов. */
    private static final long HUNGER_FULL_MS = 5 * 3600_000L;

    /** Сонливость гаснет за полчаса после пробуждения. */
    private static final long SLEEPINESS_FADE_MS = 30 * 60_000L;

    private final Path store;

    /** Когда последний раз ела; 0 — неизвестно. */
    private volatile long ateAt;
    /** Насколько сонная (0..1), гаснет от времени. */
    private volatile double sleepiness;
    private volatile long sleepinessAt;
    /** Болезнь: до какого времени и что болит. */
    private volatile long sickUntil;
    private volatile String sickWhat = "";
    /** Затёкшие мышцы/спина: до какого времени. */
    private volatile long stiffUntil;

    public Body(Path store) {
        this.store = store;
        load();
    }

    /** Поела — голод спадает. */
    public synchronized void ate() {
        ateAt = System.currentTimeMillis();
        persist();
    }

    /** Не спала ночью / проснулась разбитой. */
    public synchronized void tired(double howMuch) {
        // прибавляем к ЗАТУХАЮЩЕМУ значению: сырое поле не убывает само,
        // и второй tired() через день давал мгновенно 1.0
        sleepiness = Math.clamp(sleepiness() + howMuch, 0, 1);
        sleepinessAt = System.currentTimeMillis();
        persist();
    }

    /** Заболела: что болит и на сколько часов. */
    public synchronized void sick(String what, long hours) {
        // верхняя граница: огромное hours переполняло миллисекунды, и болезнь
        // уходила в прошлое — сразу «выздоровела», хотя ответ обещал иное
        long bounded = Math.clamp(hours, 1, 72);
        sickUntil = System.currentTimeMillis() + bounded * 3600_000L;
        sickWhat = what == null ? "" : what.strip();
        persist();
    }

    /** Выздоровела — раньше срока. */
    public synchronized void recovered() {
        sickUntil = 0;
        sickWhat = "";
        persist();
    }

    /** Затекла спина/ноги (долго сидела, шла, ехала). */
    public synchronized void stiff(long minutes) {
        // Как у sick(): без границы огромное minutes переполняло миллисекунды,
        // и «затекла» мгновенно превращалось в «прошло»
        long bounded = Math.clamp(minutes, 1, 72 * 60);
        stiffUntil = System.currentTimeMillis() + bounded * 60_000L;
        persist();
    }

    /**
     * Текущий голод 0..1 — только от её собственного «я поела» (#body ate).
     * Никакого распорядка приёмов пищи по часам: код не выдумывает завтрак
     * в 8:00 и обед в 13:30. Не ела — голода нет в контексте, пока она сама
     * не скажет, что голодна; сказала — счёт идёт от настоящего момента.
     */
    public double hunger() {
        if (ateAt <= 0) return 0;
        long since = System.currentTimeMillis() - ateAt;
        return Math.clamp((double) since / HUNGER_FULL_MS, 0, 1);
    }

    /** Знает ли она точно, когда ела в последний раз. */
    public boolean hungerKnown() {
        return ateAt > 0;
    }

    /** Текущая сонливость 0..1 с учётом затухания. */
    public synchronized double sleepiness() {
        // synchronized не для записи, а чтобы пара (sleepiness, sleepinessAt)
        // читалась целиком: tired() пишет их по очереди, и другой поток мог
        // получить новое значение со старым временем (или наоборот) — сонливость
        // на миг становилась нулевой или ложной.
        // поле могло стать NaN до гарда загрузки (старый файл) — не отравляем контекст
        if (!Double.isFinite(sleepiness) || sleepiness <= 0) {
            return 0;
        }
        long age = Math.max(0, System.currentTimeMillis() - sleepinessAt);
        double decayed = sleepiness * Math.pow(0.5, (double) age / SLEEPINESS_FADE_MS);
        return Math.clamp(decayed, 0, 1);
    }

    public boolean sick() {
        return System.currentTimeMillis() < sickUntil;
    }

    public String sickWhat() {
        return sick() ? sickWhat : "";
    }

    /** Блок для контекста: тело словами, факт, без приказа. */
    public String asPromptSuffix() {
        List<String> states = new ArrayList<>();
        double hunger = hunger();
        if (hunger > 0.55) {
            states.add(hunger > 0.85 ? "really hungry, stomach growling"
                    : "starting to get hungry");
        }
        double sleepy = sleepiness();
        if (sleepy > 0.5) {
            states.add(sleepy > 0.8 ? "barely keeping eyes open" : "sleepy, head heavy");
        }
        if (sick()) {
            states.add("not feeling well" + (sickWhat.isBlank() ? "" : " — " + sickWhat));
        }
        if (System.currentTimeMillis() < stiffUntil) {
            states.add("stiff from sitting too long");
        }
        if (states.isEmpty()) {
            return "";
        }
        return "<your_body>\nHow your body feels: " + String.join("; ", states)
                + ". Let it color how you write and what you feel like doing — or push through it.\n</your_body>";
    }

    // ── переживает перезапуск: тело не сбрасывается с процессом ──

    private void persist() {
        if (store == null) return;
        try {
            if (store.getParent() != null) Files.createDirectories(store.getParent());
            List<String> lines = List.of(
                    "ateAt=" + ateAt,
                    "sleepiness=" + sleepiness,
                    "sleepinessAt=" + sleepinessAt,
                    "sickUntil=" + sickUntil,
                    // перевод строки разорвал бы запись: load() потерял бы
                    // остаток названия болезни
                    "sickWhat=" + sickWhat.replace('\n', ' ').replace('\r', ' '),
                    "stiffUntil=" + stiffUntil);
            // AtomicFiles (уникальный tmp + fsync + dir-fsync), а не фиксированный
            // ".tmp": второй процесс или поток мог тереть общий tmp, а ошибка
            // move терялась молча на debug-уровне
            ru.rainedev.raine.storage.AtomicFiles.writeString(store,
                    String.join("\n", lines) + "\n");
        } catch (IOException e) {
            log.debug("Тело не сохранилось: {}", e.getMessage());
        }
    }

    private void load() {
        if (store == null || !Files.isRegularFile(store)) return;
        try {
            for (String line : Files.readAllLines(store, StandardCharsets.UTF_8)) {
                int at = line.indexOf('=');
                if (at <= 0) continue;
                String key = line.substring(0, at);
                String value = line.substring(at + 1);
                try {
                    switch (key) {
                        case "ateAt" -> ateAt = Long.parseLong(value);
                        case "sleepiness" -> {
                            double parsed = Double.parseDouble(value);
                            // NaN/Infinity из ручной правки файла: clamp(NaN) — сам
                            // NaN, и он отравлял поле навсегда (сонливость в
                            // контексте пропадала, tired() давал NaN). Роняем
                            // только эту строку в общий catch ниже через NFE.
                            if (!Double.isFinite(parsed)) throw new NumberFormatException(value);
                            sleepiness = parsed;
                        }
                        case "sleepinessAt" -> sleepinessAt = Long.parseLong(value);
                        case "sickUntil" -> sickUntil = Long.parseLong(value);
                        case "sickWhat" -> sickWhat = value;
                        case "stiffUntil" -> stiffUntil = Long.parseLong(value);
                        default -> { }
                    }
                } catch (NumberFormatException ignored) {
                    // битая строка — теряем только её
                }
            }
        } catch (IOException e) {
            log.debug("Тело не прочиталось: {}", e.getMessage());
        }
    }
}
