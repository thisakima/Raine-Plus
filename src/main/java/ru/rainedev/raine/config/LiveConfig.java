package ru.rainedev.raine.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Следит за файлом настроек и подхватывает правку на ходу — так же, как
 * промпты.
 * <p>
 * Меняется не всё: номер телефона и папку сессии на живую не подменить, да и
 * незачем — как и почти все доступы и адреса, для них честно сообщается, что
 * нужен перезапуск. Горячей осталась температура модели: голос — то, что
 * правят чаще всего, и перезапускать ради него бота обидно.
 */
public final class LiveConfig implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LiveConfig.class);

    /** Реже проверять незачем, чаще — тревожить диск впустую. */
    private static final long CHECK_SECONDS = 30;

    private final Path file;
    private final List<Consumer<Config>> listeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService watcher =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("raine-config").factory());

    private final Config initial;
    private volatile Config current;
    private volatile List<String> restartRequired = List.of();

    public List<String> restartRequired() { return restartRequired; }

    static List<String> restartChanges(Config initial, Config fresh) {
        var changes = new java.util.ArrayList<String>();
        // поведенческих горячих настроек больше нет: пороги памяти, история
        // чата и журнал — константы кода. Горячей осталась только температура (ниже).
        var hot = java.util.Set.<String>of();
        for (var component : Config.class.getRecordComponents()) {
            if (hot.contains(component.getName())) continue;
            try {
                Object before = component.getAccessor().invoke(initial);
                Object after = component.getAccessor().invoke(fresh);
                // Температура применяется на живой клиент (RaineApp зовёт
                // setLiveTemperature); модель/адрес/ключ в том же компоненте
                // остаются стартовыми. Без этой ветки смена только температуры
                // ложно требовала перезапуск.
                if ("llm".equals(component.getName())
                        && before instanceof Config.Llm a && after instanceof Config.Llm b
                        && java.util.Objects.equals(a.baseUrl(), b.baseUrl())
                        && java.util.Objects.equals(a.model(), b.model())
                        && java.util.Objects.equals(a.apiKey(), b.apiKey())) {
                    continue;
                }
                if (!java.util.Objects.equals(before, after)) changes.add(component.getName());
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
        return List.copyOf(changes);
    }
    private record FileStamp(FileTime modified, long size, Object fileKey) {}

    private volatile FileStamp seenAt;

    public LiveConfig(Path file, Config initial) {
        this.file = file;
        this.current = initial;
        this.initial = initial;
        this.seenAt = changedAt();
    }

    public Config current() {
        return current;
    }

    /** Что переприменить, когда файл поправили. Вызывается сразу и потом при каждой правке. */
    public LiveConfig onChange(Consumer<Config> listener) {
        listeners.add(listener);
        listener.accept(current);
        return this;
    }

    public void watch() {
        // Первый перечит — принудительный: файл могли поправить между
        // Config.load() в Main и созданием LiveConfig. Мтime к моменту
        // конструктора уже новый, и обычная проверка сочла бы правку старой.
        try {
            checkOnce(true);
        } catch (RuntimeException e) {
            log.warn("Первая проверка настроек сорвалась: {}", e.getMessage());
        }
        // Обёртка обязательна: scheduleWithFixedDelay молча прекращает повторы,
        // если задача бросила исключение. Одна неожиданная ошибка не должна
        // навсегда отключать горячую перезагрузку настроек.
        watcher.scheduleWithFixedDelay(() -> {
            try {
                checkOnce(false);
            } catch (RuntimeException e) {
                log.warn("Проверка настроек сорвалась, продолжаю следить: {}", e.getMessage());
            }
        }, CHECK_SECONDS, CHECK_SECONDS, TimeUnit.SECONDS);
        log.info("Слежу за {}: правки подхватываются на ходу", file);
    }

    /** @return true, если файл поправили и настройки переприменены */
    boolean checkOnce() {
        return checkOnce(false);
    }

    private boolean checkOnce(boolean force) {
        FileStamp loadStartedAt = changedAt();
        if (!force && Objects.equals(loadStartedAt, seenAt)) {
            return false;
        }
        Config reloaded;
        try {
            // без sync: наблюдатель не должен дописывать удалённые ключи и
            // менять mtime — иначе правка «откатывается» и теряется
            reloaded = Config.load(file, false);
        } catch (RuntimeException e) {
            // с испорченным файлом продолжаем на прежних настройках: остановиться
            // из-за опечатки посреди разговора — худшее, что можно сделать.
            // seenAt НЕ обновляем: порванная запись будет перечитана при
            // следующей проверке, как только редактор допишет файл
            log.error("Настройки не перечитались, остаюсь на прежних: {}", e.getMessage());
            return false;
        }
        // обновляем метку только если за время чтения файл не поменяли снова:
        // иначе дописанная во время загрузки правка была бы молча пропущена
        FileStamp afterLoad = changedAt();
        if (!Objects.equals(afterLoad, loadStartedAt)) {
            // файл поменяли, пока читали: перечитаем на следующем тике
            return false;
        }
        seenAt = afterLoad;
        current = reloaded;
        restartRequired = restartChanges(initial, reloaded);
        if (!restartRequired.isEmpty()) log.warn("Для применения настроек нужен перезапуск: {}", restartRequired);
        listeners.forEach(listener -> {
            try {
                listener.accept(reloaded);
            } catch (RuntimeException e) {
                log.warn("Настройка не применилась: {}", e.getMessage());
            }
        });
        log.info("Настройки перечитаны");
        return true;
    }

    private FileStamp changedAt() {
        try {
            var attrs = Files.readAttributes(file, BasicFileAttributes.class);
            return new FileStamp(attrs.lastModifiedTime(), attrs.size(), attrs.fileKey());
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public void close() {
        watcher.shutdownNow();
    }
}
