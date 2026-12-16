package ru.rainedev.raine.console;

import java.io.PrintStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Красивый терминальный интерфейс: вместо потока логов — одна живая панель.
 * <p>
 * Сверху шапка с именем, состоянием, моделью, временем работы и счётчиками,
 * ниже — лента последних событий её дня (что делает, с кем говорит, что
 * публикует). Панель перерисовывается по таймеру, а строки логов, которые
 * раньше сыпались в консоль, идут в ленту уже очищенными и человеческими.
 * <p>
 * Если терминал не поддерживает управляющие последовательности (или вывод
 * в файл), интерфейс тихо отключается и остаётся обычный лог — чтобы
 * `./gradlew run > log` не превращался в кашу из escape-кодов.
 */
public final class TerminalUi {

    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String DIM = "\u001B[2m";
    private static final String PINK = "\u001B[38;5;211m";
    private static final String VIOLET = "\u001B[38;5;140m";
    private static final String GREEN = "\u001B[38;5;114m";
    private static final String YELLOW = "\u001B[38;5;222m";
    private static final String RED = "\u001B[38;5;203m";
    private static final String BLUE = "\u001B[38;5;111m";
    private static final String GREY = "\u001B[38;5;245m";

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final int MAX_FEED = 14;
    private static final int FEED_WIDTH = 96;

    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static volatile TerminalUi instance;

    private final PrintStream out;
    private final Deque<Entry> feed = new ArrayDeque<>();
    private final long startedNanos = System.nanoTime();
    private final boolean ansi;
    private final String name;
    private final String model;
    private final Thread renderer;

    /** Что показать в шапке: фазу, где она, чем занята — спрашиваем у жизни. */
    private volatile Supplier<Snapshot> snapshot = Snapshot::empty;

    private record Entry(LocalTime at, String level, String text) {}

    /** Живое состояние для шапки. */
    public record Snapshot(String phase, String place, String activity, String feeling,
                           int energy, boolean online, boolean resting, int queued) {
        public static Snapshot empty() {
            return new Snapshot("запускается", "", "", "", 100, false, false, 0);
        }
    }

    /** Пауза ANSI-рендера. Интерактивная панель (Lanterna) владеет экраном:
     *  пока она открыта, прямой вывод сюда ломал бы её картинку. Лента при
     *  этом продолжает копить события — панель их читает через recentEvents(). */
    private static final AtomicBoolean PAUSED = new AtomicBoolean();

    public static void paused(boolean value) {
        PAUSED.set(value);
    }

    private TerminalUi(PrintStream out, boolean ansi, String name, String model) {
        this.out = out;
        this.ansi = ansi;
        this.name = name;
        this.model = model;
        this.renderer = Thread.ofVirtual().name("raine-terminal-ui").unstarted(this::loop);
    }

    /** Включает панель, если вывод идёт в терминал. Повторный вызов — ничего. */
    public static void start(String name, String model) {
        if (!STARTED.compareAndSet(false, true)) return;
        boolean ansi = stdoutIsTerminal() && !"dumb".equals(System.getenv("TERM"));
        if (!ansi) {
            // вывод не в терминал (файл, пайп) или терминал без цвета:
            // панели не будет, и обычный лог должен остаться нетронутым —
            // instance НЕ выставляем, иначе консольный аппендер замолчит
            return;
        }
        TerminalUi ui = new TerminalUi(System.out, ansi, name, model);
        instance = ui;
        ui.renderer.start();
    }

    public static TerminalUi active() {
        return instance;
    }

    /** Откуда брать состояние шапки. */
    public void snapshot(Supplier<Snapshot> supplier) {
        this.snapshot = supplier == null ? Snapshot::empty : supplier;
    }

    /** Строка в ленту событий: уровень, текст. */
    public void event(String level, String message) {
        if (message == null || message.isBlank()) return;
        synchronized (feed) {
            feed.addLast(new Entry(LocalTime.now(), level, clean(message)));
            while (feed.size() > MAX_FEED) feed.removeFirst();
        }
    }

    /** Раздел-заголовок в ленте: «проснулась», «начала снимать» и т. п. */
    public void section(String text) {
        event("HEAD", text);
    }

    /** Снимок ленты событий для интерактивной панели (InteractiveUi). */
    public record FeedEntry(java.time.LocalTime at, String level, String text) {}

    public java.util.List<FeedEntry> recentEvents() {
        synchronized (feed) {
            return feed.stream().map(e -> new FeedEntry(e.at(), e.level(), e.text())).toList();
        }
    }

    /** stdout — настоящий терминал (/dev/pts|/dev/tty), а не файл/пайп.
     *  System.console() под gradle run всегда null, поэтому смотрим /proc. */
    public static boolean stdoutIsTerminal() {
        try {
            String target = java.nio.file.Files.readSymbolicLink(
                    java.nio.file.Path.of("/proc/self/fd/1")).toString();
            return target.startsWith("/dev/pts/") || target.startsWith("/dev/tty");
        } catch (Exception e) {
            return System.console() != null;
        }
    }

    /** Жив ли ANSI-рендер (терминал есть и не «dumb»). */
    public boolean ansi() {
        return ansi;
    }

    /** Имя персонажа и модель — InteractiveUi берёт их для шапки. */
    public String characterName() { return name; }
    public String modelName() { return model; }

    private void loop() {
        if (!ansi) {
            // без цвета панель нечитаема: отдаём обычный лог
            return;
        }
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (!PAUSED.get()) {
                    draw();
                }
                Thread.sleep(Duration.ofSeconds(1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // сорванная перерисовка не должна ронять жизнь
            }
        }
    }

    private void draw() {
        Snapshot s = snapshot.get();
        StringBuilder b = new StringBuilder();
        // поднимаем курсор в начало и перерисовываем весь экран
        b.append("\u001B[H\u001B[2J");
        b.append(header(s));
        b.append("\n");
        b.append(feedBlock());
        b.append("\n");
        b.append(footer(s));
        out.print(b);
        out.flush();
    }

    private String header(Snapshot s) {
        // монотонные часы: перевод времени/DST не должен давать «-30 мин»
        Duration uptime = Duration.ofNanos(Math.max(0, System.nanoTime() - startedNanos));
        String state = s.resting() ? YELLOW + "спит" + RESET
                : s.online() ? GREEN + "на связи" + RESET
                : GREY + "нет связи" + RESET;
        StringBuilder b = new StringBuilder();
        b.append(PINK).append(BOLD).append("  🌸 ").append(name).append(RESET);
        b.append(GREY).append("  ·  ").append(RESET).append(state);
        b.append(GREY).append("  ·  ").append(uptime(uptime)).append(RESET);
        b.append("\n");
        b.append(GREY).append("  ").append(model).append(RESET);
        b.append(GREY).append("   ·   ответов сегодня: ").append(RESET)
                .append(Stats.today());
        if (s.queued() > 0) {
            b.append(GREY).append("   ·   в очереди: ").append(RESET).append(s.queued());
        }
        b.append("\n");
        StringBuilder where = new StringBuilder();
        // эти поля пишет модель (сцена, чувство): ESC/перевод строки в них
        // стирал бы экран и рвал разметку панели, как и в ленте событий
        String phase = clean(s.phase());
        String place = clean(s.place());
        String activity = clean(s.activity());
        String feeling = clean(s.feeling());
        if (!phase.isBlank()) where.append(VIOLET).append(phase).append(RESET);
        if (!place.isBlank()) where.append(GREY).append(" · ").append(RESET).append(place);
        if (!activity.isBlank()) where.append(GREY).append(" · ").append(RESET).append(activity);
        if (!feeling.isBlank()) where.append(DIM).append("  (").append(feeling).append(")").append(RESET);
        if (!where.isEmpty()) {
            b.append("  ").append(where);
        }
        b.append("\n");
        b.append(GREY).append("  ").append("─".repeat(60)).append(RESET);
        return b.toString();
    }

    private String feedBlock() {
        StringBuilder b = new StringBuilder();
        synchronized (feed) {
            for (Entry e : feed) {
                b.append("  ").append(GREY).append(e.at().format(CLOCK)).append(RESET).append("  ");
                b.append(style(e.level(), e.text()));
                b.append("\n");
            }
            if (feed.isEmpty()) {
                b.append("  ").append(GREY).append("тихо…").append(RESET).append("\n");
            }
        }
        return b.toString();
    }

    private String style(String level, String text) {
        String color = switch (level == null ? "" : level) {
            case "HEAD" -> PINK + BOLD;
            case "WARN" -> YELLOW;
            case "ERROR" -> RED;
            case "GOOD" -> GREEN;
            case "SAY", "SENT" -> BLUE;
            default -> "";
        };
        // по кодовым точкам: substring мог оставить полусуррогат эмодзи
        String line = ru.rainedev.raine.phone.ControlMarkers.cut(text, FEED_WIDTH);
        return color.isEmpty() ? line : color + line + RESET;
    }

    private String footer(Snapshot s) {
        return GREY + "  " + "─".repeat(60) + RESET + "\n"
                + GREY + "  Ctrl+C — мягко остановить и сохранить разговор\n" + RESET;
    }

    private static String uptime(Duration d) {
        long h = d.toHours(), m = d.toMinutesPart();
        return h > 0 ? h + " ч " + m + " мин" : m + " мин";
    }

    /** Убираем из логов служебную мишуру: имя логгера, лишние пробелы. */
    private static String clean(String message) {
        String t = message.strip();
        if (t.startsWith("r.r.")) {
            int at = t.indexOf(" - ");
            if (at > 0) t = t.substring(at + 3);
        }
        // ESC и прочие управляющие символы в чужом тексте рвали бы панель:
        // модель пишет их в логи через свои сообщения, а панель печатает
        // строку как есть между своими escape-кодами
        StringBuilder out = new StringBuilder(t.length());
        t.codePoints().forEach(c -> {
            // Управляющие заменяем пробелом, а не выбрасываем: иначе «first\nsecond»
            // склеивалось в «firstsecond» — потеря границы слов в ленте панели
            out.appendCodePoint(c >= 0x20 && c != 0x7F ? c : ' ');
        });
        return out.toString().replaceAll("\\s+", " ");
    }
}
