package ru.rainedev.raine.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BoundedReadTest {

    private HttpServer server;
    private HttpClient client;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        client.close();
    }

    @Test
    void timeoutCoversTheBodyAfterHeadersAndFirstByteArrive() {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstByte = new CountDownLatch(1);
        server.createContext("/response", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write('a');
                exchange.getResponseBody().flush();
                firstByte.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                    assertThrows(HttpTimeoutException.class, () ->
                            BoundedRead.sendText(client, request(Duration.ofSeconds(2)), 32, "Тест")));
            assertEquals(0, firstByte.getCount(), "Сервер начал передавать тело до таймаута");
        } finally {
            release.countDown();
        }
    }

    @Test
    void checksActualBytesOfAChunkedResponseEvenWithoutContentLength() throws Exception {
        byte[] text = "привет".getBytes(StandardCharsets.UTF_8);
        server.createContext("/response", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(text);
            }
        });
        var request = request(Duration.ofSeconds(5));
        assertThrows(BoundedRead.TooLargeException.class,
                () -> BoundedRead.sendText(client, request, text.length - 1, "Тест"));
        assertEquals("привет", BoundedRead.sendText(client, request, text.length, "Тест").body());
    }

    @Test
    void errorBodyIsSkippedEntirelyWhenErrorLimitIsZero() {
        server.createContext("/response", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(500, 0);
                var out = exchange.getResponseBody();
                // медленное тело: если клиент его вычитывает, ответ не
                // уложится в две секунды и тест это поймает
                for (int i = 0; i < 60; i++) {
                    out.write(new byte[1024]);
                    out.flush();
                    Thread.sleep(50);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException ignored) {
                // клиент оборвал соединение — это и есть пропуск тела
            }
        });
        var request = request(Duration.ofSeconds(10));
        assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertEquals(500, BoundedRead.sendBytes(client, request, 64, 0, "Тест").statusCode()));
    }

    private HttpRequest request(Duration timeout) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/response"))
                .timeout(timeout).build();
    }
}
