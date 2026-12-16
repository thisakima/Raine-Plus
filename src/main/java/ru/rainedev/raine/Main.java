package ru.rainedev.raine;

import it.tdlight.Init;
import it.tdlight.Log;
import it.tdlight.Slf4JLogMessageHandler;
import it.tdlight.client.APIToken;
import it.tdlight.client.AuthenticationSupplier;
import it.tdlight.client.SimpleTelegramClientFactory;
import it.tdlight.client.TDLibSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.config.Config;

public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) throws Exception {
        // AWT используется для обработки изображений в памяти. Браузер и
        // терминальная панель не зависят от доступа JVM к X11.
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true");
        }
        Config config = Config.load();

        // проверить память можно и не поднимая Telegram: так видно ровно одно —
        // запрос и что на него ответил дневник
        if (args.length > 0 && args[0].equals("recall")) {
            ru.rainedev.raine.cli.RecallCommand.run(config, String.join(" ", java.util.Arrays.asList(args).subList(
                    1, args.length)));
            return;
        }

        Init.init();
        // подробность TDLib: 1 — только ошибки, 3 — видно, что приходит с сервера
        Log.setLogMessageHandler(Integer.getInteger("raine.tdlib.verbosity", 1),
                new Slf4JLogMessageHandler());

        try (SimpleTelegramClientFactory factory = new SimpleTelegramClientFactory()) {
            TDLibSettings settings = TDLibSettings.create(new APIToken(config.apiId(), config.apiHash()));
            settings.setDatabaseDirectoryPath(config.sessionDir().resolve("data"));
            settings.setDownloadedFilesDirectoryPath(config.sessionDir().resolve("downloads"));

            // в списке активных сеансов Telegram видно устройство и приложение.
            // Значения по умолчанию выдают стороннего клиента с первого взгляда
            settings.setDeviceModel("MacBook Pro");
            settings.setSystemVersion("macOS 14.5");
            settings.setApplicationVersion("1.0");
            settings.setSystemLanguageCode("ru");

            var builder = factory.builder(settings);
            var authentication = AuthenticationSupplier.user(config.phone());

            // заглянуть и ничего не делать: когда она молчит, первым делом надо
            // понять, дошло ли сообщение вообще
            if (args.length > 0 && args[0].equals("peek")) {
                try (var client = builder.build(authentication)) {
                    ru.rainedev.raine.cli.PeekCommand.run(client);
                }
                return;
            }

            // Живая панель в терминале вместо потока логов. Если вывод не в
            // терминал (перенаправлен в файл), панель не включается и остаётся
            // обычный лог — escape-коды не должны попадать в файл.
            // Включаем только для обычного запуска: peek/recall печатают в
            // stdout напрямую, и панель стирала бы их вывод.
            ru.rainedev.raine.console.TerminalUi.start(config.character().name(),
                    config.llm().model());

            try (RaineApp app = new RaineApp(builder, authentication, config)) {
                // Ctrl+C и kill — обычный способ остановить бота, и оба должны
                // давать ей договорить и сохранить разговор, а не рвать на полуслове
                Thread farewell = new Thread(() -> {
                    try {
                        app.close();
                    } catch (Exception e) {
                        log.warn("При остановке что-то пошло не так", e);
                    }
                }, "raine-farewell");
                Runtime.getRuntime().addShutdownHook(farewell);

                app.start();
                // SIGTERM во время start(): close() уже погасил панель, и
                // открывать новую после него нельзя — её никто не закроет.
                if (app.isClosing()) {
                    return;
                }
                // панель спрашивает живое состояние у самой жизни
                var ui = ru.rainedev.raine.console.TerminalUi.active();
                if (ui != null) ui.snapshot(app::snapshot);
                // если терминал живой, поверх старой панели открываем
                // интерактивную: вкладки, кнопки, мышь. Не открылась — остаётся
                // прежняя ANSI-панель или обычный лог
                ru.rainedev.raine.console.InteractiveUi.start(new ru.rainedev.raine.console.InteractiveUi.App() {
                    @Override public ru.rainedev.raine.console.TerminalUi.Snapshot snapshot() { return app.snapshot(); }
                    @Override public void wakeUp() { app.wakeUp(); }
                    @Override public String restFor(java.time.Duration d, boolean untilMorning) { return app.restFor(d, untilMorning); }
                    @Override public java.util.List<ru.rainedev.raine.console.InteractiveUi.App.QueuedNotification> queuedNotifications() {
                        return app.queuedNotificationTexts().stream()
                                .map(n -> new ru.rainedev.raine.console.InteractiveUi.App.QueuedNotification(n.display(), n.discardKey()))
                                .toList();
                    }
                    @Override public int discardNotifications(String fragment) { return app.discardNotifications(fragment); }
                    @Override public String deliveryStatus() { return app.deliveryStatus(); }
                    @Override public ru.rainedev.raine.console.TerminalUi ui() { return ui; }
                });
                app.client().waitForExit();
            }
        }
    }
}
