package ru.rainedev.raine.telegram;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Ответы Telegram, которые за один ход спрашиваются по нескольку раз.
 * <p>
 * Число обращений к Telegram ограничено, а одно и то же сообщение проверяется
 * и на цитату, и на пересылку, и на правку. Держать такое вечно нельзя —
 * текст правят, — поэтому запись живёт считанные секунды: внутри одного хода
 * это один запрос вместо пяти, а между ходами данные всегда свежие.
 *
 * @param <K> ключ
 * @param <V> что хранится
 */
final class ShortLivedCache<K, V> {

    private static final class Entry<V> {
        private final V value;
        private final long at = System.nanoTime();

        private Entry(V value) { this.value = value; }
    }

    private final Map<K, Entry<V>> entries = new ConcurrentHashMap<>();
    private final long lifetimeNanos;

    ShortLivedCache(long lifetimeMillis) {
        this.lifetimeNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(lifetimeMillis);
    }

    /** Считает значение, если его нет или оно устарело. */
    V get(K key, Function<K, V> compute) {
        Entry<V> entry = entries.get(key);
        if (entry == null) {
            Entry<V> loading = new Entry<>(null);
            Entry<V> previous = entries.putIfAbsent(key, loading);
            entry = previous == null ? loading : previous;
        }
        if (entry.value != null && System.nanoTime() - entry.at < lifetimeNanos) {
            return entry.value;
        }
        V value;
        try {
            value = compute.apply(key);
        } catch (RuntimeException e) {
            if (entry.value == null) entries.remove(key, entry);
            throw e;
        }
        // Редактирование или удаление сообщения может вызвать forget(), пока
        // старый запрос ещё летит. Такой ответ не должен восстановить запись.
        if (value != null) {
            entries.replace(key, entry, new Entry<>(value));
        } else {
            entries.remove(key, entry);
        }
        // ключи, которые больше не спрашивают, иначе остаются навсегда
        if (entries.size() > 1024) {
            long now = System.nanoTime();
            entries.entrySet().removeIf(e -> now - e.getValue().at >= lifetimeNanos);
        }
        return value;
    }

    /** То же для запросов, которые могут ничего не вернуть. */
    Optional<V> optional(K key, Function<K, Optional<V>> compute) {
        return Optional.ofNullable(get(key, k -> compute.apply(k).orElse(null)));
    }

    void forget(K key) {
        entries.remove(key);
    }

    void clear() {
        entries.clear();
    }
}
