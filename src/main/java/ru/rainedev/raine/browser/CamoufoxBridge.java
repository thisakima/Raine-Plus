package ru.rainedev.raine.browser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Клиент Camoufox-моста (firefox_bridge.py): антидетект Firefox для сайтов,
 * режущих автоматизацию (TikTok и подобные). Playwright-сборка палится их
 * SDK, Camoufox — нет: webdriver убран на уровне сборки, TLS-отпечаток
 * системный, фингерпринт живой.
 * <p>
 * Мост поднимается отдельным процессом ({@code firefox_bridge.py},
 * venv_calls) и слушает 127.0.0.1 — протокол: JSON-строка запроса, JSON-строка
 * ответа.
 */
public final class CamoufoxBridge implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CamoufoxBridge.class);

    public static final int DEFAULT_PORT = 19879;

    private final ObjectMapper mapper = new ObjectMapper();
    private final int port;
    /** Параметры собственного запуска: по ним call() поднимает мост заново. */
    private Path venvPython;
    private Path bridgeScript;
    private boolean headless;
    private String display;
    /** Громкость звука браузера: нужен при переподъёме моста после сбоя. */
    private double volumeScale;
    /** Профиль/локаль/таймзона/окно/UA: тоже нужны при переподъёме. */
    private BrowserOptions options = BrowserOptions.DEFAULTS;

    /**
     * Настройки браузера, которые раньше читались из конфига и не применялись:
     * профиль (входы на сайты!), локаль, таймзона, размер окна, строка UA.
     */
    public record BrowserOptions(String profileDir, String locale, String timezone,
                                 int width, int height, String userAgent, String libraryDir) {
        public static final BrowserOptions DEFAULTS =
                new BrowserOptions(null, null, null, 0, 0, null, null);

        /** В переменные окружения моста: пустые значения не перекрывают дефолты. */
        void applyTo(java.util.Map<String, String> env) {
            if (profileDir != null && !profileDir.isBlank()) env.put("FF_BRIDGE_PROFILE", profileDir);
            if (locale != null && !locale.isBlank()) env.put("FF_BRIDGE_LOCALE", locale);
            if (timezone != null && !timezone.isBlank()) env.put("FF_BRIDGE_TIMEZONE", timezone);
            if (width > 0 && height > 0) {
                env.put("FF_BRIDGE_WIDTH", String.valueOf(width));
                env.put("FF_BRIDGE_HEIGHT", String.valueOf(height));
            }
            if (userAgent != null && !userAgent.isBlank()) env.put("FF_BRIDGE_UA", userAgent);
            // раньше ключ читался в Config и никуда не применялся (мёртвый):
            // каталог библиотек Firefox теперь уходит мосту в LD_LIBRARY_PATH
            if (libraryDir != null && !libraryDir.isBlank()) env.put("FF_BRIDGE_LIBRARY_DIR", libraryDir);
        }
    }
    private volatile Socket socket;
    private volatile BufferedReader reader;
    private volatile java.io.OutputStream writer;
    /** Общий с мостом секрет: без него локальный клиент не выполнит ни команды. */
    private final String token;
    /** Запущенный нами процесс моста; null, если подключились к чужому. */
    private volatile Process launchedProcess;
    /** Сериализует именно обмен с мостом (один запрос — один ответ). */
    private final Object ioLock = new Object();
    /** Закрыт ли мост: реконнект вне лока проверяет это перед установкой. */
    private volatile boolean closed;

    private CamoufoxBridge(int port) {
        this.port = port;
        this.token = loadOrCreateToken(false);
    }

    private static final Path TOKEN_FILE = Path.of("data", "browser", "bridge.token");

    /**
     * Токен канала команд. При запуске моста файл создаётся (права 600), при
     * простом подключении только читается: переподключение после рестарта
     * Java должно видеть тот же секрет, что получил уже живой мост.
     */
    private static String loadOrCreateToken(boolean create) {
        try {
            if (Files.isRegularFile(TOKEN_FILE)) {
                String saved = Files.readString(TOKEN_FILE, StandardCharsets.UTF_8).strip();
                if (saved.length() >= 16) {
                    return saved;
                }
            }
        } catch (Exception ignored) {
        }
        String created = java.util.UUID.randomUUID().toString().replace("-", "")
                + java.util.UUID.randomUUID().toString().replace("-", "");
        if (!create) {
            return created;
        }
        try {
            ru.rainedev.raine.storage.AtomicFiles.writeString(TOKEN_FILE, created + "\n");
            try {
                Files.setPosixFilePermissions(TOKEN_FILE,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignored) {
                // не-POSIX ФС: права выставит umask
            }
        } catch (Exception e) {
            log.warn("Не удалось сохранить токен моста: {}", e.getMessage());
        }
        return created;
    }

    /** Подключается к уже запущенному мосту; null — мост не поднят. */
    public static CamoufoxBridge connect(int port) {
        CamoufoxBridge bridge = new CamoufoxBridge(port);
        try {
            bridge.socket = new Socket("127.0.0.1", port);
            bridge.socket.setTcpNoDelay(true);
            bridge.socket.setSoTimeout(120_000);
            bridge.reader = new BufferedReader(new InputStreamReader(bridge.socket.getInputStream(), StandardCharsets.UTF_8));
            bridge.writer = bridge.socket.getOutputStream();
            log.info("Camoufox-мост подключён на :{}", port);
            return bridge;
        } catch (Exception e) {
            log.debug("Camoufox-мост на :{} не поднят: {}", port, e.getMessage());
            bridge.closeQuietly();
            return null;
        }
    }

    /**
     * Подключается на DEFAULT_PORT, а если мост не поднят — стартует его.
     * display — виртуальный Xvfb-дисплей (например ":99") или null: тогда
     * браузер живёт на реальном дисплее, как раньше.
     * volumeScale — громкость звука в браузере (0 — беззвучно, 1 — как у человека).
     * options — профиль, локаль, таймзона, размер окна, UA: раньше эти
     * настройки читались из конфига и никуда не применялись.
     */
    public static CamoufoxBridge connectOrLaunch(Path venvPython, Path bridgeScript,
                                                 boolean headless, String display, double volumeScale,
                                                 BrowserOptions options) {
        return connectOrLaunch(DEFAULT_PORT, venvPython, bridgeScript, headless, display, volumeScale, options);
    }

    /** Как предыдущий, но на заданном порту (переподъём из call() идёт на свой порт инстанса). */
    public static CamoufoxBridge connectOrLaunch(int port, Path venvPython, Path bridgeScript,
                                                 boolean headless, String display, double volumeScale,
                                                 BrowserOptions options) {
        BrowserOptions opts = options == null ? BrowserOptions.DEFAULTS : options;
        // файл с токеном должен существовать до старта моста: Python читает
        // его тем же путём, а Java потом шлёт этот токен в каждой команде
        String bridgeToken = loadOrCreateToken(true);
        CamoufoxBridge bridge = connect(port);
        if (bridge != null) {
            bridge.venvPython = venvPython;
            bridge.bridgeScript = bridgeScript;
            bridge.headless = headless;
            bridge.display = display;
            bridge.volumeScale = volumeScale;
            // профиль/локаль/таймзона/окно/UA нужны при переподъёме из call()
            bridge.options = opts;
            return bridge;
        }
        Process process = null;
        try {
            List<String> command = new ArrayList<>(List.of(venvPython.toString(), bridgeScript.toString()));
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.environment().put("FF_BRIDGE_HEADLESS", headless ? "true" : "false");
            if (display != null && !display.isBlank()) {
                pb.environment().put("FF_BRIDGE_DISPLAY", display);
            }
            pb.environment().put("FF_BRIDGE_VOLUME", String.valueOf(volumeScale));
            // мост слушает FF_BRIDGE_PORT: кастомный порт инстанса обязан уйти и сюда,
            // иначе connect() по своему порту никогда не дождётся поднимающегося моста
            pb.environment().put("FF_BRIDGE_PORT", String.valueOf(port));
            pb.environment().put("FF_BRIDGE_TOKEN", bridgeToken);
            opts.applyTo(pb.environment());
            pb.redirectErrorStream(true);
            process = pb.start();
            final Process started = process;
            // журнал моста в отдельный файл: не мешает основному журналу
            Path logFile = Path.of("logs", "camoufox-bridge.log");
            if (logFile.getParent() != null) Files.createDirectories(logFile.getParent());
            try {
                // единственный лог без ротации: обрезаем при старте моста,
                // если перерос разумный размер
                if (Files.exists(logFile) && Files.size(logFile) > 10_000_000) {
                    Files.writeString(logFile, "--- обрезано при старте моста (было > 10 МБ) ---\n");
                }
            } catch (java.io.IOException ignored) {
            }
            Thread logPump = new Thread(() -> {
                try (var in = new BufferedReader(new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8));
                     var out = Files.newBufferedWriter(logFile, StandardCharsets.UTF_8,
                             java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        out.write(line);
                        out.newLine();
                        out.flush();
                    }
                } catch (Exception ignored) {
                }
            }, "camoufox-bridge-log");
            logPump.setDaemon(true);
            logPump.start();
            // ждём подъёма сокета до 40 секунд (запуск браузера небыстрый)
            for (int attempt = 0; attempt < 40; attempt++) {
                Thread.sleep(1000);
                bridge = connect(port);
                if (bridge != null) {
                    // процесс наш — close() обязан его погасить, иначе осиротеет
                    bridge.launchedProcess = process;
                    bridge.venvPython = venvPython;
                    bridge.bridgeScript = bridgeScript;
                    bridge.headless = headless;
                    bridge.display = display;
                    // громкость нужна при переподъёме из call(): без неё браузер
                    // после сбоя перезапускался бы навсегда беззвучным
                    bridge.volumeScale = volumeScale;
                    // профиль/локаль/таймзона/окно/UA — те же, что при первом запуске
                    bridge.options = opts;
                    return bridge;
                }
                if (!process.isAlive()) {
                    log.warn("Процесс Camoufox-моста умер при запуске, см. {}", logFile);
                    return null;
                }
            }
            // так и не поднялся за отведённое время: гасим, чтобы не остался
            // висеть чужой процесс с открытым окном браузера
            log.warn("Camoufox-мост не поднялся за 40 с, гашу процесс");
            destroyTree(process, false);
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                destroyTree(process, true);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) destroyTree(process, true);
        } catch (Exception e) {
            log.warn("Не удалось запустить Camoufox-мост: {}", e.getMessage());
            if (process != null) destroyTree(process, false);
        }
        return null;
    }

    /**
     * Переподключение — ВНЕ ioLock: подъём моста занимает до ~40 с, и раньше
     * synchronized call() держал монитор всё это время, замораживая всех
     * пользователей моста и close(). Здесь лок берётся только на установку
     * сокетов и на сам обмен.
     */
    private CamoufoxBridge reconnect() {
        // Остановка окончательна: без этой проверки гонка с close() могла
        // поднять новый Python/Firefox уже во время teardown и подержать профиль
        if (closed) {
            return null;
        }
        CamoufoxBridge fresh = connect(port);
        if (fresh == null && venvPython != null && !closed) {
            fresh = connectOrLaunch(port, venvPython, bridgeScript, headless, display, volumeScale, options);
        }
        if (fresh == null) {
            return null;
        }
        if (closed) {
            fresh.close();
            return null;
        }
        boolean adopted = false;
        boolean keepExisting = false;
        synchronized (ioLock) {
            if (closed) {
                // решаем ниже: закрыть fresh уже вне лока
            } else if (writer != null && socket != null && !socket.isClosed()) {
                // чужой уже живой сокет не трогаем
                keepExisting = true;
            } else {
                Process ours = fresh.launchedProcess;
                if (ours != null) {
                    fresh.launchedProcess = null;
                    this.launchedProcess = ours;
                }
                this.socket = fresh.socket;
                this.reader = fresh.reader;
                this.writer = fresh.writer;
                // fresh как объект больше не нужен: сокеты уехали к нам
                fresh.socket = null;
                fresh.reader = null;
                fresh.writer = null;
                adopted = true;
            }
        }
        // close() ждёт процесс до 10 с: под ioLock это замораживало всех
        if (!adopted) {
            fresh.close();
        }
        if (closed) {
            return null;
        }
        return adopted || keepExisting ? this : null;
    }

    private JsonNode call(JsonNode request) throws Exception {
        // Токен — в каждой команде: мост на loopback не должен слушаться
        // любого локального процесса или страницы, отправившей форму сюда.
        if (request instanceof ObjectNode object) {
            object.put("token", token);
        }
        // Прошлый обрыв мог не переподключиться: тогда ссылки нулевые, и
        // writer.write упал бы NPE вместо внятного «мост недоступен». Пробуем
        // восстановиться здесь же — иначе браузер мёртв до перезапуска.
        if (writer == null) {
            if (reconnect() == null) {
                throw new IllegalStateException("Мост недоступен: соединение не восстановлено");
            }
        }
        // обмен — под ioLock (один запрос — один ответ на проводе); реконнект
        // после обрыва — СНАРУЖИ лока, иначе подъём моста (~40 с) морозит всех
        java.net.Socket usedSocket = null;
        try {
            synchronized (ioLock) {
                if (writer == null) {
                    throw new java.net.SocketException("нет соединения");
                }
                usedSocket = socket;
                writer.write((mapper.writeValueAsString(request) + "\n").getBytes(StandardCharsets.UTF_8));
                writer.flush();
                String line = reader.readLine();
                // null — чистый EOF: мост закрыл соединение, не бросив исключения.
                // Раньше это выходило наружу как «Мост закрыл соединение» без
                // переподключения, и каждая следующая команда падала так же до
                // перезапуска процесса — браузер оставался мёртвым навсегда.
                if (line == null) throw new java.net.SocketException("мост закрыл соединение (EOF)");
                JsonNode reply = mapper.readTree(line);
                // Команду нельзя повторять вслепую. Пустой ответ, ok=false
                // или подтверждение другой команды не доказывают успех.
                if (reply == null || !reply.isObject()
                        || (reply.has("action") && !reply.path("action").equals(request.path("action")))
                        || (!reply.has("error") && !com.fasterxml.jackson.databind.node.BooleanNode.TRUE.equals(reply.path("ok")))) {
                    return mapper.createObjectNode().put("error",
                            "Нет подтверждения действия от браузера. Проверь экран перед повтором.");
                }
                return reply;
            }
        } catch (java.net.SocketTimeoutException | java.net.SocketException e) {
            // сокет молчал дольше таймаута или умер. Команду НЕ повторяем:
            // она могла уже выполниться на мосту, и повтор клика или отправки
            // был бы двойным действием. Переподключаемся, чтобы мост остался
            // пригодным для следующей команды, и честно сообщаем наверх.
            log.debug("Соединение с мостом оборвалось ({}), переподключаюсь без повтора", e.getMessage());
            synchronized (ioLock) {
                // Закрываем ровно тот сокет, на котором сорвался наш обмен:
                // другой поток мог уже установить здоровое соединение, и
                // безусловное обнуление полей убило бы его.
                if (this.socket == usedSocket) {
                    this.socket = null;
                    this.reader = null;
                    this.writer = null;
                }
            }
            // Свой сокет закрываем в любом случае: если его уже заменили,
            // он больше не используется, но иначе оставался бы открытым
            if (usedSocket != null) {
                try {
                    usedSocket.close();
                } catch (Exception ignored) {
                }
            }
            // переподъём вне лока: пока он идёт, другие потоки не стоят на мониторе
            reconnect();
            throw new IllegalStateException(
                    "Мост оборвался во время действия — оно могло выполниться. Проверь экран, прежде чем повторять. " + e.getMessage());
        }
    }

    public String navigate(String url) {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "navigate").put("url", url));
            return r.path("error").isMissingNode()
                    ? "Opened " + r.path("url").asText() + " — " + r.path("title").asText()
                    : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Текст страницы (body innerText) — основной «зрительный» канал для модели. */
    public String text() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "text"));
            return r.path("error").isMissingNode() ? r.path("text").asText() : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Адрес активной вкладки; null — мост недоступен, пусто или активная
     *  не помечена при нескольких вкладках (тогда не знаем, чей текст —
     *  честная атрибуция важнее полноты факта в соц-памяти). */
    public String currentUrl() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "tabs"));
            if (!r.path("error").isMissingNode()) return null;
            JsonNode pages = r.path("pages");
            if (pages.isEmpty()) return null;
            for (int i = pages.size() - 1; i >= 0; i--) {
                JsonNode page = pages.get(i);
                if (page.path("current").asBoolean(false)) {
                    String url = page.path("url").asText("");
                    return url.isBlank() ? null : url;
                }
            }
            // пометки нет (старый мост): одна вкладка — она и текущая
            if (pages.size() == 1) {
                String url = pages.get(0).path("url").asText("");
                return url.isBlank() ? null : url;
            }
            // несколько вкладок без пометки: не знаем, чей текст — честнее null
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** HTML страницы — когда текста мало и нужны атрибуты. */
    public String html() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "html"));
            return r.path("error").isMissingNode() ? r.path("html").asText() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Снимок с фактическим пространством. Мост в песочнице может отдать
     * page-снимок вместо window («note» об этом говорит) — раньше поле
     * space выбрасывалось, и клик по «оконным» пикселям уезжал не туда:
     * page-пиксели без хромовой рамки ≠ window-пиксели. Вызывающий обязан
     * смотреть {@code actualSpace}.
     */
    public record Screenshot(String base64, String actualSpace, String note) {}

    public Screenshot screenshotShot() {
        return screenshotShot("page");
    }

    public Screenshot screenshotShot(String space) {
        try {
            var req = mapper.createObjectNode().put("action", "screenshot").put("space", space);
            JsonNode r = call(req);
            if (r.path("error").isMissingNode() && r.has("img")) {
                String actual = r.path("space").asText(space);
                String note = r.path("note").asText("");
                if (!note.isBlank()) {
                    log.warn("Мост отдал снимок не в запрошенном пространстве: {}", note);
                }
                return new Screenshot(r.path("img").asText(), actual, note);
            }
            return null;
        } catch (Exception e) {
            log.debug("Скриншот через мост не удался: {}", e.getMessage());
            return null;
        }
    }

    /** Совместимость: только base64 (пространство НЕ гарантируется). */
    public String screenshot() {
        Screenshot shot = screenshotShot("page");
        return shot == null ? null : shot.base64();
    }

    /**
     * Снимок: space="page" — содержимое страницы, space="window" — всё окно
     * (вкладки, адресная строка, всплывающие вопросы сайта).
     */
    public String screenshot(String space) {
        Screenshot shot = screenshotShot(space);
        return shot == null ? null : shot.base64();
    }

    /** Клики по сайту; координаты пикселями полного окна (space="window") или страницы. */
    public String click(int x, int y, String scale) {
        return click(x, y, scale, "page");
    }

    /** Клики по сайту; координаты пикселями полного окна (space="window") или страницы. */
    public String click(int x, int y, String scale, String space) {
        return click(x, y, scale, space, "left", false);
    }

    /** Клик любой кнопкой мыши; двойной — по двойному нажатию. */
    public String click(int x, int y, String scale, String space, String button, boolean doubleClick) {
        try {
            var req = mapper.createObjectNode().put("action", "click")
                    .put("x", x).put("y", y).put("scale", scale).put("space", space)
                    .put("button", button == null || button.isBlank() ? "left" : button)
                    .put("double", doubleClick);
            JsonNode r = call(req);
            return r.path("error").isMissingNode() ? "Клик сделан." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Клик по рамке браузера или всплывающему вопросу сайта (реальный клик ОС). */
    public String uiClick(int x, int y, String button, boolean doubleClick) {
        try {
            var req = mapper.createObjectNode().put("action", "ui_click")
                    .put("x", x).put("y", y);
            if (button != null && !button.isBlank()) req.put("button", button);
            req.put("double", doubleClick);
            JsonNode r = call(req);
            return r.path("error").isMissingNode() ? "Клик сделан." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    public String type(String text) {
        return enterText(mapper.createObjectNode().put("action", "type"), text);
    }

    /** Надёжный ввод в contenteditable/inputs через playwright fill: заменяет содержимое. */
    public String fill(String selector, String text) {
        return enterText(mapper.createObjectNode().put("action", "fill").put("selector", selector), text);
    }

    private String enterText(ObjectNode request, String text) {
        request.put("text", text);
        JsonNode result;
        try {
            result = call(request);
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
        if (result.has("error")) return "Ошибка: " + result.path("error").asText();
        return result.path("ok").asBoolean(false) ? "Введено." : "Ошибка: нет подтверждения ввода.";
    }

    public String key(String key) {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "key").put("key", key));
            return r.path("error").isMissingNode() ? "Нажато." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /**
     * Прокрутка колесом мыши: доходит и до внутренних прокручиваемых
     * контейнеров (лента TikTok живёт во внутреннем div), в отличие от
     * window.scrollBy, который двигает только сам документ.
     */
    public String scroll(int dx, int dy) {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "scroll").put("dx", dx).put("dy", dy));
            return r.path("error").isMissingNode() ? "Прокручено." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Свободный путь точек: рисование и слайдеры капч. */
    public String drag(List<int[]> points) {
        return drag(points, "page");
    }

    /** Точки с полного окна (space="window") или со страницы. */
    public String drag(List<int[]> points, String space) {
        try {
            var req = mapper.createObjectNode().put("action", "drag").put("space", space);
            var arr = req.putArray("points");
            for (int[] p : points) {
                arr.addObject().put("x", p[0]).put("y", p[1]);
            }
            JsonNode r = call(req);
            return r.path("error").isMissingNode() ? "Перетаскивание сделано." : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Свободное рисование: путь ведётся мелкими человеческими шагами. */
    public String draw(List<int[]> points, String space) {
        try {
            var req = mapper.createObjectNode().put("action", "draw").put("space", space);
            var arr = req.putArray("points");
            for (int[] p : points) {
                arr.addObject().put("x", p[0]).put("y", p[1]);
            }
            JsonNode r = call(req);
            return r.path("error").isMissingNode()
                    ? "Штрих проведён по " + points.size() + " точкам."
                    : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    public String evalJs(String js) {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "eval").put("js", js));
            return r.path("error").isMissingNode() ? r.path("value").asText() : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }


    /** Довести курсор до точки живым движением — без клика. */
    public String move(int x, int y, String scale, String space) {
        var req = mapper.createObjectNode().put("action", "move")
                .put("x", x).put("y", y).put("scale", scale).put("space", space);
        return simple(req, "Курсор доведён до " + x + "," + y + ".");
    }

    /** Навести курсор и задержаться: меню и подсказки открываются от наведения. */
    public String hover(int x, int y, String scale, String space, double holdSeconds) {
        var req = mapper.createObjectNode().put("action", "hover")
                .put("x", x).put("y", y).put("scale", scale).put("space", space)
                .put("hold", holdSeconds);
        return simple(req, "Курсор наведён на " + x + "," + y + " и задержался.");
    }

    /** Нажать кнопку мыши и не отпускать — выделение, ползунки, перетаскивание. */
    public String pressMouse(String button) {
        return simple(mapper.createObjectNode().put("action", "press").put("button", button),
                "Кнопка " + button + " нажата.");
    }

    /** Отпустить кнопку мыши. */
    public String releaseMouse(String button) {
        return simple(mapper.createObjectNode().put("action", "release").put("button", button),
                "Кнопка " + button + " отпущена.");
    }

    /** Выбрать пункт в нативном выпадающем списке. */
    public String select(String selector, String value, String label, int index) {
        var req = mapper.createObjectNode().put("action", "select").put("selector", selector);
        if (value != null) req.put("value", value);
        else if (label != null) req.put("label", label);
        else if (index >= 0) req.put("index", index);
        else return "Ошибка: для выбора нужен value, label или index.";
        return simple(req, "Пункт выбран.");
    }

    /** Назад, вперёд или перезагрузить. */
    public String history(String direction) {
        return simple(mapper.createObjectNode().put("action", "history").put("direction", direction),
                "Страница обновлена (" + direction + ").");
    }

    /** Открыть новую вкладку. */
    public String openTab(String url) {
        var req = mapper.createObjectNode().put("action", "tab_open");
        if (url != null && !url.isBlank()) req.put("url", url);
        return simple(req, "Новая вкладка открыта.");
    }

    /** Переключиться на вкладку по номеру. */
    public String switchTab(int index) {
        return simple(mapper.createObjectNode().put("action", "tab_switch").put("index", index),
                "Переключилась на вкладку " + index + ".");
    }

    /** Закрыть вкладку по номеру; -1 — текущую. */
    public String closeTabAt(int index) {
        var req = mapper.createObjectNode().put("action", "tab_close");
        if (index >= 0) req.put("index", index);
        return simple(req, "Вкладка закрыта.");
    }

    /** Приложить файл к полю загрузки на сайте. */
    public String upload(String selector, String path) {
        return simple(mapper.createObjectNode().put("action", "upload")
                .put("selector", selector).put("path", path), "Файл приложен.");
    }

    /** Скачать файл по клику и узнать, куда он лёг. */
    public String download(int x, int y, String scale, String space, String selector, String dir, int timeoutSeconds) {
        if (timeoutSeconds <= 0) timeoutSeconds = 20;
        var req = mapper.createObjectNode().put("action", "download");
        if (selector != null && !selector.isBlank()) req.put("selector", selector);
        else if (x >= 0 && y >= 0) req.put("x", x).put("y", y).put("scale", scale).put("space", space);
        else return "Ошибка: укажи селектор или обе координаты ссылки.";
        if (dir != null && !dir.isBlank()) req.put("dir", dir);
        req.put("timeout", timeoutSeconds);
        try {
            JsonNode r = call(req);
            if (!r.path("error").isMissingNode()) return "Ошибка: " + r.path("error").asText();
            return "Скачано: " + r.path("path").asText() + " (" + r.path("filename").asText() + ")";
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Общий путь: послать команду и вернуть текст успеха или ошибки. */
    private String simple(com.fasterxml.jackson.databind.node.ObjectNode req, String success) {
        try {
            JsonNode r = call(req);
            return r.path("error").isMissingNode() ? success : "Ошибка: " + r.path("error").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Список открытых вкладок: номер, адрес и заголовок каждой. */
    public String tabs() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "tabs"));
            if (!r.path("error").isMissingNode()) return "Ошибка: " + r.path("error").asText();
            var out = new StringBuilder();
            JsonNode pages = r.path("pages");
            for (int i = 0; i < pages.size(); i++) {
                JsonNode page = pages.get(i);
                out.append(i).append(": ");
                if (page.path("current").asBoolean(false)) out.append("[текущая] ");
                out.append(page.path("title").asText(""))
                        .append(" — ").append(page.path("url").asText("")).append('\n');
            }
            return out.isEmpty() ? "Нет открытых вкладок." : out.toString().strip();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /**
     * Записать звук, который сейчас играет в браузере.
     * <p>
     * Видео, музыка, голос в ролике — человек, смотрящий их, слышит, и она
     * должна слышать тоже. Мост выводит звук браузера в виртуальный выход и
     * записывает его оттуда.
     *
     * @return записанный WAV и признак, играло ли что-то на странице.
     *         Пусто, если записать не удалось вовсе.
     */
    public java.util.Optional<Recording> listen(double seconds) {
        try {
            // Сначала будим звук: браузер держит видео на паузе до «жеста»,
            // и без этого запись была бы тишиной при живой картинке
            try {
                call(mapper.createObjectNode().put("action", "unmute"));
            } catch (Exception ignored) {
                // не получилось разбудить — всё равно пробуем записать
            }
            ObjectNode request = mapper.createObjectNode().put("action", "audio");
            request.put("seconds", seconds);
            JsonNode r = call(request);
            if (!r.path("error").isMissingNode()) {
                log.debug("Звук браузера не записался: {}", r.path("error").asText());
                return java.util.Optional.empty();
            }
            String encoded = r.path("audio").asText("");
            if (encoded.isBlank()) {
                return java.util.Optional.empty();
            }
            byte[] audio = java.util.Base64.getDecoder().decode(encoded);
            if (audio.length == 0) {
                return java.util.Optional.empty();
            }
            // playing=0 значит, что на странице ничего не звучало: тишина в
            // записи — не «в ролике тихо», а «ролик не включён». Это разные
            // вещи, и путать их значит уверенно рассказывать небылицы
            return java.util.Optional.of(new Recording(audio, r.path("playing").asInt(0) > 0));
        } catch (Exception e) {
            log.debug("Мост не отдал звук: {}", e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /** Записанный звук страницы и играло ли что-то в этот момент. */
    public record Recording(byte[] wav, boolean wasPlaying) {}

    /** Сохранить закладку: адрес текущей страницы или заданный URL. */
    public String bookmark(String url, String title) {
        try {
            var req = mapper.createObjectNode().put("action", "bookmark");
            if (url != null && !url.isBlank()) req.put("url", url);
            if (title != null && !title.isBlank()) req.put("title", title);
            JsonNode r = call(req);
            if (!r.path("error").isMissingNode()) return "Ошибка: " + r.path("error").asText();
            if (r.path("note").asText("").equals("already bookmarked")) {
                return "Уже в закладках: " + r.path("url").asText();
            }
            return "В закладках (" + r.path("total").asInt() + "): " + r.path("title").asText()
                    + " — " + r.path("url").asText();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Список закладок: названия и адреса. */
    public String bookmarks() {
        try {
            JsonNode r = call(mapper.createObjectNode().put("action", "bookmarks"));
            if (!r.path("error").isMissingNode()) return "Ошибка: " + r.path("error").asText();
            JsonNode items = r.path("bookmarks");
            if (items.isEmpty()) return "Закладок нет — сохрани нужную через #camoufox_bookmark.";
            var out = new StringBuilder();
            for (int i = 0; i < items.size(); i++) {
                JsonNode item = items.get(i);
                String title = item.path("title").asText("");
                out.append("- ").append(title.isEmpty() ? item.path("url").asText() : title)
                        .append(" — ").append(item.path("url").asText()).append('\n');
            }
            return out.toString().strip();
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Убрать закладку по URL или по адресу текущей страницы. */
    public String removeBookmark(String url) {
        try {
            var req = mapper.createObjectNode().put("action", "bookmark_remove");
            if (url != null && !url.isBlank()) req.put("url", url);
            JsonNode r = call(req);
            if (!r.path("error").isMissingNode()) return "Ошибка: " + r.path("error").asText();
            return "Закладка убрана (осталось " + r.path("total").asInt() + ").";
        } catch (Exception e) {
            return "Мост недоступен: " + e.getMessage();
        }
    }

    /** Погасить мост вместе со всем деревом процессов (Firefox — его потомок). */
    private static void destroyTree(Process process, boolean force) {
        process.descendants().forEach(handle -> {
            if (force) {
                handle.destroyForcibly();
            } else {
                handle.destroy();
            }
        });
        if (force) {
            process.destroyForcibly();
        } else {
            process.destroy();
        }
    }

    private void closeQuietly() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
    }

    /** Тот же ioLock, что у обмена: реконнект переписывает socket/reader/writer,
     *  и close() без лока закрыл бы старый сокет, а новый утечёт. Флаг closed
     *  ставится ДО ожидания процесса, чтобы идущий реконнект не воскресил мост. */
    @Override
    public void close() {
        closed = true;
        // Сокет закрываем ДО лока: зависшая команда держит ioLock до сокетного
        // таймаута (120 с), и остановка приложения висела бы на нём всё это
        // время. Закрытый сокет будит читателя сразу — обмен выходит с ошибкой,
        // лок освобождается, и только потом чистим ссылки под локом.
        closeQuietly();
        synchronized (ioLock) {
            closeQuietly();
            this.socket = null;
            this.reader = null;
            this.writer = null;
        }
        // если мост запущен нами — гасим его процесс вместе с браузером:
        // иначе он осиротевает, держит профиль и порт до ручного kill
        Process p = launchedProcess;
        if (p != null) {
            // Python — только верхушка: Firefox/Playwright живут его детьми.
            // SIGKILL одному Python оставлял браузер с занятым профилем.
            // Запоминаем дерево ДО SIGTERM: если Python умрёт быстро, дети
            // переподвесятся к init и p.descendants() их уже не найдёт.
            var tree = p.descendants().toList();
            destroyTree(p, false);
            try {
                if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    log.warn("Camoufox-мост не завершился за 10 с, гашу принудительно");
                    destroyTree(p, true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                destroyTree(p, true);
            }
            // кто пережил SIGTERM — добиваем по снимку дерева
            for (ProcessHandle child : tree) {
                if (child.isAlive()) child.destroyForcibly();
            }
            launchedProcess = null;
        }
    }
}
