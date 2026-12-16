package ru.rainedev.raine.console;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/**
 * Логи — в терминальную ленту.
 * <p>
 * Раньше каждая строка печаталась в консоль и уезжала вверх; теперь тот же
 * поток идёт в живую панель, которую можно читать как её день. Всё по-прежнему
 * пишется в файл {@code logs/raine.log} — панель только показывает.
 */
public final class PanelAppender extends AppenderBase<ILoggingEvent> {

    /** Технический шум, которому в ленте не место: он есть в файле лога. */
    private static final java.util.regex.Pattern NOISE = java.util.regex.Pattern.compile(
            "поставлено в очередь|Большой запрос к модели|Контекст переполнен|Уже записано|"
                    + "Уведомление из чата|Пересмотр памяти|Дневник загружен|Рабочая память обновлена|"
                    + "Слушаю|Запрос к модели|Входящее из чата|Загружено |Слежу за config|уже поднят, использую|мост подключён на|доступны всегда");

    /** Пульс жизни «тик» — только целым словом: подстрока выкидывала
     *  «политика», «критика», «романтика» и прочие живые строки. */
    private static boolean isHeartbeat(String text) {
        String stripped = text.strip();
        return stripped.equals("тик") || stripped.equals("Тик") || stripped.equals("tick");
    }

    @Override
    protected void append(ILoggingEvent event) {
        TerminalUi ui = TerminalUi.active();
        if (ui == null) return;
        Level level = event.getLevel();
        String text = event.getFormattedMessage();
        if (text == null || text.isBlank()) return;
        // её собственные слова и действия — отдельным цветом
        String label = switch (level.toInt()) {
            case Level.ERROR_INT -> "ERROR";
            case Level.WARN_INT -> "WARN";
            default -> level == Level.INFO ? "" : "DEBUG";
        };
        if (label.isEmpty() && text.startsWith("Действия:")) {
            ui.event("HEAD", text);
            return;
        }
        if (!"WARN".equals(label) && !"ERROR".equals(label)
                && (isHeartbeat(text) || NOISE.matcher(text).find())) {
            return;
        }
        ui.event(label, text);
    }
}
