package ru.rainedev.raine.console;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.TextColor;
import com.googlecode.lanterna.gui2.*;
import com.googlecode.lanterna.gui2.dialogs.MessageDialog;
import com.googlecode.lanterna.gui2.dialogs.MessageDialogButton;
import com.googlecode.lanterna.input.KeyType;
import com.googlecode.lanterna.screen.Screen;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.DefaultTerminalFactory;
import com.googlecode.lanterna.terminal.Terminal;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Интерактивная панель на Lanterna: альтернативный экран терминала,
 * вкладки, кнопки, поддержка мыши. Открывается, если вывод — живой
 * терминал; закрывается по q / F10 (бот продолжает работать), а при
 * невозможности открыть TUI вызывающий код откатывается на TerminalUi.
 * <p>
 * Слева — «жизнь»: шапка с состоянием и лента событий (та же, что писала
 * старая ANSI-панель). Справа — вкладки: Действия (сон/будить), Очередь,
 * Статистика.
 */
public final class InteractiveUi {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int FEED_LINES = 14;

    private static volatile InteractiveUi active;

    /** Всё, что панели нужно знать о приложении. Небольшой интерфейс вместо
     *  прямой зависимости от RaineApp: так панель можно собрать и в тестах. */
    public interface App {
        TerminalUi.Snapshot snapshot();
        void wakeUp();
        String restFor(Duration duration, boolean untilMorning);
        List<QueuedNotification> queuedNotifications();

        /** Плейсхолдер для совместимости: записи с текстом и ключом. */
        record QueuedNotification(String display, String discardKey) {}
        int discardNotifications(String fragment);
        String deliveryStatus();
        TerminalUi ui();
        default long repliesToday() { return Stats.today(); }
        default long repliesYesterday() {
            var d = java.time.LocalDate.now().minusDays(1);
            long[] v = Stats.forDay(d);
            return v[0] + v[1];
        }
        default long repliesTotal() { return Stats.total(); }
    }

    private final App app;
    private final long startedNanos = System.nanoTime();
    private final AtomicBoolean closed = new AtomicBoolean();
    private Screen screen;
    private MultiWindowTextGUI gui;
    private Thread loopThread;

    private Label headerLabel;
    private Label deliveryLabel;
    private Label stateLabel;
    private Panel feedPanel;
    private Panel queueListPanel;
    private Label statsLabel;

    private InteractiveUi(App app) {
        this.app = app;
    }

    /** После программной остановки панель не открывается заново: закрывать
     *  её уже некому, и терминал остался бы на альтернативном экране. */
    private static volatile boolean stopRequested;

    /**
     * Пытается открыть интерактивную панель. Возвращает true, если вышло;
     * false — терминал не поддерживает TUI, вызывающий остаётся на TerminalUi.
     */
    public static boolean start(App app) {
        if (stopRequested || !TerminalUi.stdoutIsTerminal()) {
            return false;   // панель уже погашена или stdout — файл/пайп
        }
        // Один замок на старт/стоп: stop() во время open() раньше видел
        // active==null, ничего не делал, а панель потом всё равно открывалась
        // и оставалась на альтернативном экране после закрытия приложения.
        synchronized (LIFECYCLE) {
            if (stopRequested || active != null) return false;
            InteractiveUi ui = new InteractiveUi(app);
            try {
                ui.open();
            } catch (Exception | LinkageError e) {
                return false;
            }
            // окно могли закрыть (q/F10) прямо во время open: не оставляем
            // active ссылкой на уже погашенную панель
            if (ui.closed.get()) {
                return false;
            }
            active = ui;
            return true;
        }
    }

    private static final Object LIFECYCLE = new Object();

    /** Закрыть панель программно (например, при остановке приложения). */
    public static void stop() {
        synchronized (LIFECYCLE) {
            stopRequested = true;
            InteractiveUi current = active;
            if (current != null) current.shutdown();
        }
    }

    private void open() throws IOException {
        // программная остановка могла прийти во время старта: тогда дальше не
        // идём, иначе paused(true) и GUI-насос оживали после shutdown, а окно
        // уже никто не закрывал — терминал оставался в альтернативном экране
        if (closed.get()) {
            return;
        }
        // наш экран — экран TerminalUi больше не рисует
        TerminalUi.paused(true);
        boolean started = false;
        try {
            Terminal terminal = new DefaultTerminalFactory(System.out, System.in, null)
                    .setPreferTerminalEmulator(false)
                    .createTerminal();
            screen = new TerminalScreen(terminal);
            screen.startScreen();
            started = true;
            // отдельный GUI-поток: SameTextGUIThread (дефолт) не запускает насос
            // вообще — окно оставалось чёрным и не реагировало
            gui = new MultiWindowTextGUI(new SeparateTextGUIThread.Factory(), screen,
                    new DefaultWindowManager(), null, null);
            // start() живёт в AsynchronousTextGUIThread, не в интерфейсе
            ((com.googlecode.lanterna.gui2.AsynchronousTextGUIThread) gui.getGUIThread()).start();

            BasicWindow window = new BasicWindow("");
            window.setHints(java.util.Set.of(Window.Hint.FULL_SCREEN, Window.Hint.NO_DECORATIONS));
            window.setComponent(buildRoot());
            // под замком: shutdown() из чужого потока (остановка приложения)
            // закрывает окно только через это поле, иначе терял бы GUI-насос
            synchronized (shutdownLock) {
                this.window = window;
            }

            // q / F10 — закрыть панель, F1..F3 — вкладки
            window.addWindowListener(new WindowListener() {
                @Override public void onResized(Window w, TerminalSize size, TerminalSize old) { }
                @Override public void onMoved(Window w, com.googlecode.lanterna.TerminalPosition p,
                                              com.googlecode.lanterna.TerminalPosition old) { }
                @Override public void onInput(Window w, com.googlecode.lanterna.input.KeyStroke stroke,
                                              AtomicBoolean handled) {
                    if (stroke.getKeyType() == KeyType.Character
                            && stroke.getCharacter() == 'q' && !stroke.isAltDown() && !stroke.isCtrlDown()) {
                        w.close();
                        handled.set(true);
                    } else if (stroke.getKeyType() == KeyType.F10) {
                        w.close();
                        handled.set(true);
                    } else if (stroke.getKeyType() == KeyType.F1
                            || stroke.getKeyType() == KeyType.F2
                            || stroke.getKeyType() == KeyType.F3) {
                        currentTab = stroke.getKeyType() == KeyType.F1 ? 0
                                : stroke.getKeyType() == KeyType.F2 ? 1 : 2;
                        Runnable sw = tabSwitcher;
                        if (sw != null) sw.run();
                        handled.set(true);
                    }
                }
                @Override public void onUnhandledInput(Window w, com.googlecode.lanterna.input.KeyStroke stroke,
                                                       AtomicBoolean handled) { }
            });

            // окно живёт в выделенном GUI-потоке (pump); закрытие окна (q/F10
            // или программное) замечает waitUntilClosed и гасит панель
            gui.addWindow(window);
            Thread.ofVirtual().name("raine-interactive-ui-window").start(() -> {
                try {
                    window.waitUntilClosed();
                } catch (RuntimeException ignored) {
                }
                shutdown();
            });
            // рендер-поток: раз в секунду обновляем живые данные
            loopThread = Thread.ofVirtual().name("raine-interactive-ui").start(this::loop);
        } catch (Exception | LinkageError e) {
            // после startScreen() терминал уже в альтернативном экране:
            // без отката он остался бы без UI и без обычного вывода.
            // GUI-насос гасим ДО экрана: иначе он продолжал бы рисовать
            // в остановленный screen и сыпал бы исключениями.
            if (gui != null) {
                try {
                    var pump = (com.googlecode.lanterna.gui2.AsynchronousTextGUIThread) gui.getGUIThread();
                    pump.stop();
                    pump.waitForStop(2, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    // не глотаем прерывание: вызывающий (shutdown hook) должен
                    // знать, что его просили остановиться
                    Thread.currentThread().interrupt();
                } catch (RuntimeException ignored) {
                }
            }
            if (started) {
                try { screen.stopScreen(); } catch (Exception ignored) { }
            }
            TerminalUi.paused(false);
            throw e;
        }
    }

    private volatile Runnable tabSwitcher;
    private volatile int currentTab;

    private void switchTab(int index) {
        currentTab = index;
    }

    private Panel buildRoot() {
        headerLabel = new Label("");
        stateLabel = new Label("");
        deliveryLabel = new Label("");
        feedPanel = new Panel(new LinearLayout());

        Panel leftTop = new Panel(new LinearLayout())
                .addComponent(headerLabel)
                .addComponent(stateLabel)
                .addComponent(deliveryLabel)
                .addComponent(new EmptySpace());
        Panel left = new Panel(new BorderLayout())
                .addComponent(leftTop.withBorder(Borders.singleLine("жизнь")), BorderLayout.Location.TOP)
                .addComponent(feedPanel.withBorder(Borders.singleLine("лента")),
                        BorderLayout.Location.CENTER);

        Panel[] pages = { actionsPage(), queuePage(), statsPage() };
        Panel pageHolder = new Panel(new BorderLayout());
        pageHolder.addComponent(pages[0], BorderLayout.Location.CENTER);
        // F1..F3 из слушателя окна — через volatile-флаг, который забирает
        // refresh-поток: сам слушатель работает в GUI-насосе, и трогать
        // раскладку оттуда безопасно, но флаг проще и дешевле
        tabSwitcher = () -> {
            pageHolder.removeAllComponents();
            pageHolder.addComponent(pages[currentTab], BorderLayout.Location.CENTER);
        };

        Panel tabs = new Panel(new LinearLayout(Direction.HORIZONTAL));
        for (int i = 0; i < pages.length; i++) {
            int index = i;
            tabs.addComponent(new Button(TAB_TITLES[i], () -> showPage(pageHolder, pages, index)));
        }

        Panel rightColumn = new Panel(new BorderLayout())
                .addComponent(tabs, BorderLayout.Location.TOP)
                .addComponent(pageHolder.withBorder(Borders.singleLine()), BorderLayout.Location.CENTER);

        return new Panel(new BorderLayout())
                .addComponent(left, BorderLayout.Location.CENTER)
                .addComponent(rightColumn, BorderLayout.Location.RIGHT);
    }

    private static final String[] TAB_TITLES = { "F1·Действия", "F2·Очередь", "F3·Статистика" };

    private void showPage(Panel holder, Panel[] pages, int index) {
        holder.removeAllComponents();
        holder.addComponent(pages[index], BorderLayout.Location.CENTER);
    }

    // ---------- страницы

    private Panel actionsPage() {
        stateLabel.setVisible(true);
        return new Panel(new LinearLayout())
                .addComponent(new EmptySpace())
                .addComponent(new Button("☀  Разбудить", () -> {
                    app.wakeUp();
                    toast("Разбудила: она поднимется и разберёт очередь.");
                }))
                .addComponent(new EmptySpace())
                .addComponent(new Button("🌙  Подремать 15 мин", () ->
                        restAsync(Duration.ofMinutes(15), false)))
                .addComponent(new Button("🌜  Спать до утра", () ->
                        restAsync(Duration.ofHours(8), true)));
    }

    /** Сон блокирует до пробуждения — на GUI-потоке его ждать нельзя: панель
     *  перестала бы перерисовываться и принимать клики. Ждём на виртуальном
     *  потоке, результат показываем через GUI-поток. */
    private void restAsync(Duration duration, boolean untilMorning) {
        Thread.ofVirtual().name("raine-ui-rest").start(() -> {
            String result = app.restFor(duration, untilMorning);
            if (!closed.get()) toast(result);
        });
    }

    private Panel queuePage() {
        queueListPanel = new Panel(new LinearLayout());
        return new Panel(new BorderLayout())
                .addComponent(new EmptySpace(), BorderLayout.Location.TOP)
                .addComponent(queueListPanel, BorderLayout.Location.CENTER);
    }

    private Panel statsPage() {
        statsLabel = new Label("");
        return new Panel(new LinearLayout())
                .addComponent(new EmptySpace())
                .addComponent(statsLabel);
    }

    private void toast(String message) {
        if (gui == null || closed.get()) return;
        gui.getGUIThread().invokeLater(() ->
                MessageDialog.showMessageDialog(gui, "Панель", message, MessageDialogButton.OK));
    }

    // ---------- обновление данных

    private void loop() {
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            try {
                refresh();
                Thread.sleep(Duration.ofSeconds(1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // сорванная перерисовка не роняет жизнь
            }
        }
    }

    private void refresh() {
        TerminalUi.Snapshot s = app.snapshot();
        List<String> header = headerLines(s);
        List<String> feed = feedLines();
        List<App.QueuedNotification> queue = app.queuedNotifications();
        List<String> stats = statsLines(s);
        String delivery = app.deliveryStatus();
        gui.getGUIThread().invokeLater(() -> {
            if (closed.get()) return;
            headerLabel.setText(String.join("\n", header));
            stateLabel.setText(s.resting() ? "сейчас: спит 💤" : "сейчас: активна");
            deliveryLabel.setText(delivery);
            feedPanel.removeAllComponents();
            for (String line : feed) {
                feedPanel.addComponent(new Label(line));
            }
            if (queueListPanel != null) {
                queueListPanel.removeAllComponents();
                if (queue.isEmpty()) {
                    queueListPanel.addComponent(new Label("пусто — разберёт по мере прихода"));
                } else {
                    for (App.QueuedNotification item : queue) {
                        Panel row = new Panel(new LinearLayout(Direction.HORIZONTAL));
                        row.addComponent(new Label("· " + item.display() + "  "));
                        row.addComponent(new Button("[сбросить]", () -> {
                            int dropped = app.discardNotifications(item.discardKey());
                            toast("Сброшено уведомлений: " + dropped);
                        }));
                        queueListPanel.addComponent(row);
                    }
                }
            }
            if (statsLabel != null) {
                statsLabel.setText(String.join("\n", stats));
            }
        });
    }

    private List<String> headerLines(TerminalUi.Snapshot s) {
        Duration uptime = Duration.ofNanos(Math.max(0, System.nanoTime() - startedNanos));
        String state = s.resting() ? "спит 💤"
                : s.online() ? "на связи ✓"
                : "нет связи ✗";
        List<String> out = new ArrayList<>();
        TerminalUi ui = app.ui();
        String name = ui != null ? ui.characterName() : "";
        String model = ui != null ? ui.modelName() : "";
        out.add(name + " · " + state + " · " + uptime(uptime));
        out.add(model + " · ответов сегодня: " + app.repliesToday());
        if (s.queued() > 0) out.add("в очереди: " + s.queued());
        String where = "";
        if (!s.phase().isBlank()) where += s.phase();
        if (!s.place().isBlank()) where += (where.isEmpty() ? "" : " · ") + s.place();
        if (!s.activity().isBlank()) where += (where.isEmpty() ? "" : " · ") + s.activity();
        if (!where.isEmpty()) out.add(where);
        return out;
    }

    private List<String> feedLines() {
        List<String> out = new ArrayList<>();
        TerminalUi ui = app.ui();
        if (ui == null) {
            return List.of("…");
        }
        var events = ui.recentEvents();
        int from = Math.max(0, events.size() - FEED_LINES);
        for (TerminalUi.FeedEntry e : events.subList(from, events.size())) {
            String line = e.at().format(CLOCK) + "  " + e.text();
            line = ru.rainedev.raine.phone.ControlMarkers.cut(line, 70);
            out.add(line);
        }
        if (out.isEmpty()) out.add("тихо…");
        return out;
    }

    private List<String> statsLines(TerminalUi.Snapshot s) {
        Duration uptime = Duration.ofNanos(Math.max(0, System.nanoTime() - startedNanos));
        List<String> out = new ArrayList<>();
        out.add("время работы:     " + uptime(uptime));
        out.add("ответов сегодня:  " + app.repliesToday());
        out.add("ответов вчера:    " + app.repliesYesterday());
        out.add("ответов всего:    " + app.repliesTotal());
        out.add("очередь:          " + s.queued());
        out.add("фаза:             " + s.phase());
        out.add("место:            " + s.place());
        out.add("занятие:          " + s.activity());
        out.add("энергия:          " + s.energy() + "%");
        out.add("доставка:         " + app.deliveryStatus());
        return out;
    }

    private static String uptime(Duration d) {
        long h = d.toHours(), m = d.toMinutesPart();
        return h > 0 ? h + " ч " + m + " мин" : m + " мин";
    }

    /** Окно-поле: нужно программному закрытию из чужого потока (остановка
     *  приложения). Доступ только под {@link #shutdownLock}. */
    private BasicWindow window;
    private final Object shutdownLock = new Object();

    private void shutdown() {
        if (!closed.compareAndSet(false, true)) return;
        if (loopThread != null) loopThread.interrupt();
        if (active == this) active = null;
        synchronized (shutdownLock) {
            // stopScreen() из чужого потока рвёт GUI-насос посреди
            // processEventsAndUpdate: терминал остаётся в альтернативном
            // экране и сыплется исключениями. Закрываем окно через GUI-поток
            // и ждём подтверждения от него.
            BasicWindow w = this.window;
            if (w != null && gui != null) {
                var windowClosed = new java.util.concurrent.CountDownLatch(1);
                try {
                    gui.getGUIThread().invokeLater(() -> {
                        try { w.close(); }
                        finally { windowClosed.countDown(); }
                    });
                    // Ждём выполнения команды, а не произвольное время. Если GUI
                    // уже остановлен, не блокируем завершение приложения навсегда.
                    if (!windowClosed.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                        org.slf4j.LoggerFactory.getLogger(InteractiveUi.class)
                                .debug("Окно не подтвердило закрытие, останавливаю поток интерфейса");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IllegalStateException stopped) {
                    // GUI уже остановлен.
                }
            }
            this.window = null;
            // сначала гасим GUI-насос, потом экран: иначе pump рисовал в мёртвый screen
            if (gui != null) {
                try {
                    com.googlecode.lanterna.gui2.AsynchronousTextGUIThread pump =
                            (com.googlecode.lanterna.gui2.AsynchronousTextGUIThread) gui.getGUIThread();
                    pump.stop();
                    pump.waitForStop(2, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    // не глотаем прерывание: вызывающий (shutdown hook) должен
                    // знать, что его просили остановиться
                    Thread.currentThread().interrupt();
                } catch (RuntimeException ignored) {
                }
            }
            try {
                if (screen != null) screen.stopScreen();
            } catch (IOException ignored) { }
        }
        // экран снова принадлежит обычному выводу
        TerminalUi.paused(false);
    }
}
