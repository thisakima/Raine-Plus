package ru.rainedev.raine.storage;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.BodySubscribers;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** HTTP-ответы с ограничением размера и общим сроком ожидания, включая тело. */
public final class BoundedRead {

    private BoundedRead() {}

    /** Тело ограничено этим числом байт; больше — {@link TooLargeException}. */
    public static class TooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        public TooLargeException(String what, long limit) {
            super(what + " больше лимита " + limit + " байт");
        }
    }

    public static HttpResponse<String> sendText(HttpClient client, HttpRequest request, long limit, String what)
            throws IOException, InterruptedException {
        return send(client, request, response -> BodySubscribers.mapping(
                new LimitedBody(limit, what), bytes -> new String(bytes, StandardCharsets.UTF_8)));
    }

    /** При нулевом errorLimit тело ответа с ошибкой не читается вовсе. */
    public static HttpResponse<byte[]> sendBytes(HttpClient client, HttpRequest request, long limit,
                                                 long errorLimit, String what)
            throws IOException, InterruptedException {
        return send(client, request, response -> {
            if (response.statusCode() / 100 == 2) return new LimitedBody(limit, what);
            if (errorLimit == 0) return new SkipBody();
            return new LimitedBody(errorLimit, what);
        });
    }

    private static <T> HttpResponse<T> send(HttpClient client, HttpRequest request, BodyHandler<T> handler)
            throws IOException, InterruptedException {
        long timeoutNanos = request.timeout().orElseThrow().toNanos();
        long started = System.nanoTime();
        var pending = client.sendAsync(request, handler);
        try {
            // JDK 25 ограничивает встроенным таймером только ожидание заголовков.
            // Этот future завершается после чтения тела или после отмены подписки.
            return pending.get(timeoutNanos - (System.nanoTime() - started), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new HttpTimeoutException("Истекло время ожидания HTTP-ответа");
        } catch (InterruptedException e) {
            pending.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException("Не удалось получить HTTP-ответ", e.getCause());
        }
    }

    private static final class LimitedBody implements BodySubscriber<byte[]> {
        private final BodySubscriber<byte[]> body = BodySubscribers.ofByteArray();
        private final long limit;
        private final String what;
        private Flow.Subscription subscription;
        private long remaining;

        LimitedBody(long limit, String what) {
            this.limit = limit;
            this.remaining = limit;
            this.what = what;
        }

        @Override public CompletionStage<byte[]> getBody() { return body.getBody(); }

        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            body.onSubscribe(value);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    subscription.cancel();
                    body.onError(new TooLargeException(what, limit));
                    return;
                }
            }
            body.onNext(buffers);
        }

        @Override public void onError(Throwable error) { body.onError(error); }
        @Override public void onComplete() { body.onComplete(); }
    }

    /**
     * Отменяет подписку сразу: статус уже известен, а тело ошибки не нужно.
     * {@link BodySubscribers#replacing} здесь не годится — он вычитывает тело
     * целиком (request(Long.MAX_VALUE)) и на потоковом ответе держит вызов
     * до общего таймаута, хотя нужен только код ошибки.
     */
    private static final class SkipBody implements BodySubscriber<byte[]> {
        private final java.util.concurrent.CompletableFuture<byte[]> body =
                new java.util.concurrent.CompletableFuture<>();

        @Override public CompletionStage<byte[]> getBody() { return body; }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            subscription.cancel();
            body.complete(new byte[0]);
        }

        @Override public void onNext(List<ByteBuffer> item) { }

        @Override public void onError(Throwable error) { body.completeExceptionally(error); }

        @Override public void onComplete() { body.complete(new byte[0]); }
    }
}
