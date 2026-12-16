package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ShortLivedCacheTest {

    @Test
    void inFlightReadCannotRestoreAnInvalidatedEntry() throws Exception {
        var cache = new ShortLivedCache<String, String>(60_000);
        var started = new CompletableFuture<Void>();
        var finish = new CompletableFuture<Void>();
        var stale = CompletableFuture.supplyAsync(() -> cache.get("message", key -> {
            started.complete(null);
            finish.join();
            return "old text";
        }));

        try {
            started.get(5, TimeUnit.SECONDS);
            cache.forget("message");
        } finally {
            finish.complete(null);
        }
        assertEquals("old text", stale.get(5, TimeUnit.SECONDS));
        assertEquals("edited text", cache.get("message", key -> "edited text"));
        assertEquals("edited text", cache.get("message", key -> "unexpected reload"));
    }
}
