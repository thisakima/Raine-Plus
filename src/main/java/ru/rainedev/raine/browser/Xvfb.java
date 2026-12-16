package ru.rainedev.raine.browser;

import java.io.IOException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Виртуальный X-дисплей (Xvfb): окно браузера живёт на нём — пользователь его
 * не видит и его курсор на браузер не влияет, а xdotool/import работают как
 * на обычном X11.
 * <p>
 * Один helper обслуживает все браузеры: если дисплей уже поднят (в том числе
 * кем-то другим) — переиспользуем; гасим только тот Xvfb, что запустили сами.
 */
public final class Xvfb implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Xvfb.class);

    private final String display;
    private Process process;
    /** xdpyinfo не установлен: тогда живость проверяем по X-сокету и процессу,
     *  иначе только что запущенный исправный Xvfb убивался бы 20 раз подряд. */
    private static volatile boolean checkerMissing;

    private Xvfb(String display, Process process) {
        this.display = display;
        this.process = process;
    }

    /** Строка вида ":99" для DISPLAY. */
    public String display() {
        return display;
    }

    /**
     * Поднимает Xvfb на свободном дисплее начиная с {@code preferred}.
     * null — Xvfb недоступен (не установлен или не стартовал): вызывающий
     * работает на реальном дисплее, как раньше.
     */
    public static Xvfb start(int preferred) {
        // занятые дисплеи пропускаем: на одном может уже жить наш или чужой X
        for (int d = preferred; d < preferred + 20; d++) {
            String displayStr = ":" + d;
            if (displayUp(displayStr) || (checkerMissing && xServerAlive(d))) {
                log.info("Xvfb {}: уже поднят, использую его", displayStr);
                return new Xvfb(displayStr, null);
            }
            Process p = null;
            try {
                p = new ProcessBuilder(List.of(
                        "Xvfb", displayStr,
                        "-screen", "0", "1920x1080x24",
                        "-ac", "-nolisten", "tcp",
                        "+extension", "RANDR",
                        "+extension", "RENDER",
                        "+extension", "GLX"))
                        .redirectErrorStream(true)
                        .start();
                // даём X-серверу подняться; сразу проверяем три путями, как в
                // старом startXvfb: xdpyinfo, порт 6000+N, процесс
                Thread.sleep(1000);
                if (displayUp(displayStr) || (checkerMissing && p.isAlive() && xSocket(d))) {
                    log.info("Xvfb {}: поднят для виртуального браузера", displayStr);
                    drain(p);
                    return new Xvfb(displayStr, p);
                }
                p.destroyForcibly();
                p = null;
            } catch (InterruptedException e) {
                // поднятый Xvfb не бросаем сиротой: процесс и его лок дисплея
                // пережили бы остановку и держали порт до ручного kill
                if (p != null) p.destroyForcibly();
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                if (p != null) p.destroyForcibly();
                log.debug("Xvfb на {} не поднялся: {}", displayStr, e.getMessage());
            }
        }
        return null;
    }

    /**
     * Дисплей жив? Вывод читаем ДО ожидания: xdpyinfo пишет ~68 КБ, пайп — 64 КБ,
     * без чтения процесс блокируется на записи и waitFor не дожидается никогда.
     */
    private static boolean displayUp(String displayStr) {
        Process check = null;
        try {
            check = new ProcessBuilder("xdpyinfo", "-display", displayStr)
                    .redirectErrorStream(true).start();
            final Process process = check;
            // читаем в отдельном потоке: readAllBytes без таймаута навсегда
            // виснет, если зависший X не закроет пайп
            var reader = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (var in = process.getInputStream()) {
                    return in.readAllBytes();
                } catch (IOException e) {
                    return new byte[0];
                }
            });
            boolean done = check.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) check.destroyForcibly();
            try {
                reader.get(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException
                    | java.util.concurrent.TimeoutException e) {
                // вывод сам по себе не важен, важен код выхода
            }
            return done && check.exitValue() == 0;
        } catch (IOException e) {
            checkerMissing = true;
            log.warn("xdpyinfo не найден — проверяю Xvfb по сокету и процессу: {}", e.getMessage());
        } catch (InterruptedException e) {
            // прерванный waitFor оставлял xdpyinfo и заблокированный reader
            if (check != null) {
                check.destroyForcibly();
            }
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /** Unix-сокет дисплея — признак живого X-сервера, когда xdpyinfo нет. */
    private static boolean xSocket(int display) {
        return java.nio.file.Files.exists(
                java.nio.file.Path.of("/tmp/.X11-unix/X" + display));
    }

    /**
     * Живой ли уже существующий X-сервер, когда xdpyinfo недоступен.
     * <p>
     * Одного файла сокета мало: после SIGKILL/OOM/перезапуска контейнера
     * /tmp/.X11-unix/X99 остаётся, а сервера нет. X-сервер всегда держит
     * /tmp/.X99-lock с живым PID — по нему и отличаем остаток от живого.
     */
    private static boolean xServerAlive(int display) {
        if (!xSocket(display)) {
            return false;
        }
        try {
            String lock = java.nio.file.Files.readString(
                    java.nio.file.Path.of("/tmp/.X" + display + "-lock")).strip();
            long pid = Long.parseLong(lock.split("\\s+")[0]);
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (Exception unreadable) {
            // лок нет или он битый: сокет без процесса — остаток, не дисплей
            return false;
        }
    }

    /** Вывод Xvfb — в никуда, но читаемый: без этого он копится в пайпе. */
    private static void drain(Process p) {
        Thread t = new Thread(() -> {
            try (var in = p.getInputStream()) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            } catch (IOException ignored) {
            }
        }, "xvfb-drain");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void close() {
        Process p = process;
        if (p != null) {
            process = null;
            log.info("Xvfb {}: гашу", display);
            p.destroy();
            try {
                if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
            }
        }
    }
}
