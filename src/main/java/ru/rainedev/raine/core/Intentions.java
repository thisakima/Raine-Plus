package ru.rainedev.raine.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * То, что она затеяла и не бросила: свои дела на недели, а не на один момент.
 * <p>
 * Всё остальное состояние живёт коротко. Настроение — часы, погода внутри —
 * часы, рабочая память — три дня, дневник — события. А человек ещё и ведёт
 * линии: учит гитару, копит на что-то, пишет штуку для себя, собирается
 * разобраться с темой. Такие вещи не происходят в один ход и не исчезают
 * через три дня: к ним возвращаются, их откладывают, о них вспоминают
 * некстати — и именно они делают дни связными между собой.
 * <p>
 * Заводит и ведёт их она сама ({@link #add}, {@link #update}, {@link #done},
 * {@link #drop}). Код не придумывает за неё целей и не назначает сроков:
 * он хранит, показывает в контексте и изредка напоминает о том, что
 * затея давно не двигалась. Бросить — тоже её право, и это не провал.
 */
public final class Intentions {

    private static final Logger log = LoggerFactory.getLogger(Intentions.class);

    /** Сколько активных дел показывать в контексте: больше — уже список задач. */
    private static final int MAX_IN_PROMPT = 6;

    /** Через сколько дней тишины о затее можно ненавязчиво напомнить. */
    static final Duration NUDGE_AFTER = Duration.ofDays(4);

    /** Между напоминаниями об одном и том же — не чаще раза в неделю. */
    static final Duration NUDGE_COOLDOWN = Duration.ofDays(7);

    /** Сколько закрытых затей держать в файле: они нужны для истории, не для памяти. */
    private static final int MAX_CLOSED = 40;

    public enum Status { ACTIVE, DONE, DROPPED }

    /**
     * Одна затея.
     *
     * @param id          порядковый номер, он же ключ для инструмента
     * @param text        что она затеяла, её словами
     * @param note        что осталось / где остановилась; может быть пустым
     * @param createdAt   когда завела
     * @param updatedAt   когда последний раз двигала
     * @param nudgedAt    когда код последний раз о ней напоминал
     */
    public record Entry(long id, String text, String note, Status status,
                        long createdAt, long updatedAt, long nudgedAt) {

        public Entry withNote(String newNote, long now) {
            return new Entry(id, text, newNote, status, createdAt, now, nudgedAt);
        }

        public Entry withStatus(Status newStatus, long now) {
            return new Entry(id, text, note, newStatus, createdAt, now, nudgedAt);
        }

        public Entry nudged(long now) {
            return new Entry(id, text, note, status, createdAt, updatedAt, now);
        }

        public long ageDays(long now) {
            return Math.max(0, (now - createdAt) / 86_400_000L);
        }

        public long quietDays(long now) {
            return Math.max(0, (now - Math.max(createdAt, updatedAt)) / 86_400_000L);
        }
    }

    private final Path file;
    private final Clock clock;
    private final List<Entry> entries = new ArrayList<>();
    private long nextId = 1;

    public Intentions(Path file) {
        this(file, Clock.systemDefaultZone());
    }

    Intentions(Path file, Clock clock) {
        this.file = file;
        this.clock = clock;
        load();
    }

    /** Завести новую затею. Пустой текст — не затея. */
    public synchronized Entry add(String text, String note) {
        String clean = oneLine(text);
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("A project needs a few words about what it is.");
        }
        long now = clock.millis();
        if (nextId <= 0) {
            throw new IllegalStateException("Project id space is exhausted; reset intentions.txt");
        }
        Entry entry = new Entry(nextId, clean, oneLine(note), Status.ACTIVE, now, now, 0);
        nextId = nextId == Long.MAX_VALUE ? 0 : nextId + 1;
        entries.add(entry);
        persist();
        log.info("Затея {}: {}", entry.id(), clean);
        return entry;
    }

    /**
     * Подвинула дело: записала, что сделала, или что осталось.
     * Без заметки это просто «всё ещё в работе» — и дата сдвигается,
     * чтобы напоминание не срабатывало зря.
     */
    public synchronized boolean update(long id, String note) {
        long now = clock.millis();
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.id() != id || entry.status() != Status.ACTIVE) {
                continue;
            }
            String clean = note == null || note.isBlank() ? entry.note() : oneLine(note);
            entries.set(i, entry.withNote(clean, now));
            persist();
            return true;
        }
        return false;
    }

    /** Закончила — дело закрыто и больше не всплывает. */
    public synchronized boolean done(long id) {
        return close(id, Status.DONE);
    }

    /** Бросила. Это не провал: человек бросает начатое, и это нормально. */
    public synchronized boolean drop(long id) {
        return close(id, Status.DROPPED);
    }

    private boolean close(long id, Status status) {
        long now = clock.millis();
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.id() == id && entry.status() == Status.ACTIVE) {
                entries.set(i, entry.withStatus(status, now));
                pruneClosed();
                persist();
                return true;
            }
        }
        return false;
    }

    /**
     * Закрытые затеи копятся годами, если их не ограничивать. Активные не
     * трогаем никогда — это её жизнь; у закрытых держим только последние,
     * чтобы файл не рос бесконечно.
     */
    private void pruneClosed() {
        long closed = entries.stream().filter(entry -> entry.status() != Status.ACTIVE).count();
        if (closed <= MAX_CLOSED) {
            return;
        }
        long excess = closed - MAX_CLOSED;
        entries.sort(Comparator.comparingLong(Entry::updatedAt));
        for (int i = 0; i < entries.size() && excess > 0; ) {
            if (entries.get(i).status() == Status.ACTIVE) {
                i++;
                continue;
            }
            entries.remove(i);
            excess--;
        }
    }

    /** Активные затеи: свежие сверху. */
    public synchronized List<Entry> active() {
        return entries.stream()
                .filter(entry -> entry.status() == Status.ACTIVE)
                .sorted(Comparator.comparingLong((Entry entry) -> entry.updatedAt()).reversed())
                .toList();
    }

    /**
     * Затеи, о которых давно тихо. Не чаще раза в неделю про одну и ту же,
     * и только активные: закрытое и брошенное не ворошат.
     */
    public synchronized List<Entry> dueForNudge(int max) {
        long now = clock.millis();
        List<Entry> due = new ArrayList<>();
        for (int i = 0; i < entries.size() && due.size() < max; i++) {
            Entry entry = entries.get(i);
            if (entry.status() != Status.ACTIVE) {
                continue;
            }
            // считаем в миллисекундах, а не в «днях»: тишина в три дня и
            // двадцать три часа — это уже почти четыре, и округлять её вниз
            // значило бы напоминать на день позже нужного
            boolean quiet = now - Math.max(entry.createdAt(), entry.updatedAt()) >= NUDGE_AFTER.toMillis();
            boolean cooled = entry.nudgedAt() == 0 || now - entry.nudgedAt() >= NUDGE_COOLDOWN.toMillis();
            if (quiet && cooled) {
                entries.set(i, entry.nudged(now));
                due.add(entry);
            }
        }
        if (!due.isEmpty()) {
            persist();
        }
        return due;
    }

    /**
     * Блок для контекста. Пустая строка — затей нет, и тогда промпт молчит.
     * Формулировки — факты, а не задания: «ты начала это», а не «сделай».
     */
    public String asPrompt() {
        List<Entry> active = active();
        if (active.isEmpty()) {
            return "";
        }
        long now = clock.millis();
        StringBuilder out = new StringBuilder("<things_you're_up_to>\n");
        out.append("Things you started yourself, in your own words. Not a task list and not a duty: ")
                .append("you can pick one up, leave it alone, or drop it.\n");
        int shown = 0;
        for (Entry entry : active) {
            if (shown++ >= MAX_IN_PROMPT) {
                break;
            }
            out.append("- [").append(entry.id()).append("] ").append(entry.text());
            long age = entry.ageDays(now);
            if (age >= 1) {
                out.append(" (started ").append(age).append(age == 1 ? " day ago" : " days ago");
                long quiet = entry.quietDays(now);
                if (quiet >= 2) {
                    out.append(", untouched for ").append(quiet).append(" days");
                }
                out.append(')');
            }
            if (!entry.note().isBlank()) {
                out.append(" — where you left it: ").append(entry.note());
            }
            out.append('\n');
        }
        out.append("</things_you're_up_to>");
        return out.toString();
    }

    /** Короткий список для инструмента: что есть и под каким номером. */
    public String describe() {
        List<Entry> all = new ArrayList<>();
        synchronized (this) {
            all.addAll(entries);
        }
        if (all.isEmpty()) {
            return "You haven't started anything of your own yet.";
        }
        long now = clock.millis();
        StringBuilder out = new StringBuilder("<your_projects>\n");
        for (Entry entry : all) {
            out.append("- [").append(entry.id()).append("] ")
                    .append(entry.status() == Status.ACTIVE ? "" : "(" + entry.status().name().toLowerCase(Locale.ROOT) + ") ")
                    .append(entry.text());
            if (!entry.note().isBlank()) {
                out.append(" — ").append(entry.note());
            }
            if (entry.status() == Status.ACTIVE && entry.quietDays(now) >= 2) {
                out.append(" (quiet for ").append(entry.quietDays(now)).append(" days)");
            }
            out.append('\n');
        }
        return out.append("</your_projects>").toString();
    }

    /** Для тестов и панели: сколько активных. */
    public synchronized int activeCount() {
        return (int) entries.stream().filter(entry -> entry.status() == Status.ACTIVE).count();
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip();
    }

    // ── хранилище: простой построчный формат, как у остальных состояний ──

    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            var ids = new java.util.HashSet<Long>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split("\t", 7);
                if (parts.length < 7) {
                    continue;
                }
                try {
                    long id = Long.parseLong(parts[0]);
                    Entry entry = new Entry(id, parts[1], parts[2],
                            Status.valueOf(parts[3].toUpperCase(Locale.ROOT)),
                            Long.parseLong(parts[4]), Long.parseLong(parts[5]), Long.parseLong(parts[6]));
                    if (id <= 0 || entry.text().isBlank() || !ids.add(id)) continue;
                    entries.add(entry);
                    // Ноль означает, что последний допустимый номер уже занят.
                    // Последующие строки с меньшими id не отменяют это состояние.
                    if (id >= nextId && nextId != 0) nextId = id == Long.MAX_VALUE ? 0 : id + 1;
                } catch (RuntimeException bad) {
                    log.debug("Строка затей не разобралась: {}", line);
                }
            }
        } catch (IOException e) {
            log.warn("Затеи не прочитались: {}", e.getMessage());
        }
    }

    private void persist() {
        if (file == null) {
            return;
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            StringBuilder out = new StringBuilder("# id\ttext\tnote\tstatus\tcreated\tupdated\tnudged\n");
            for (Entry entry : entries) {
                out.append(entry.id()).append('\t')
                        .append(tabSafe(entry.text())).append('\t')
                        .append(tabSafe(entry.note())).append('\t')
                        .append(entry.status().name()).append('\t')
                        .append(entry.createdAt()).append('\t')
                        .append(entry.updatedAt()).append('\t')
                        .append(entry.nudgedAt()).append('\n');
            }
            ru.rainedev.raine.storage.AtomicFiles.writeString(file, out.toString());
        } catch (IOException e) {
            log.warn("Затеи не сохранились: {}", e.getMessage());
        }
    }

    private static String tabSafe(String value) {
        return value == null ? "" : value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
}
