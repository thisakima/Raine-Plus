package ru.rainedev.raine.console;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * Консольный вывод работает только когда панель не поднята: иначе каждая
 * строка печаталась бы дважды — в ленту и в поток, ломая картинку.
 */
public final class NoPanelFilter extends Filter<ILoggingEvent> {
    @Override
    public FilterReply decide(ILoggingEvent event) {
        return TerminalUi.active() == null ? FilterReply.NEUTRAL : FilterReply.DENY;
    }
}
