package ru.rainedev.raine.image;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.prompt.Prompts;

/**
 * Съёмка в фоне: замок, отдача результата, освобождение после сбоя.
 * <p>
 * Класс под общим таймаутом: часть проверок ждёт колбэк через
 * CountDownLatch.await() без своего предела — если фоновый поток не отдаст
 * результат, тест повис бы навсегда, а у Gradle своего таймаута на тест нет:
 * зависший прогон блокировал бы сборку целиком.
 */
@org.junit.jupiter.api.Timeout(30)
class ImageGeneratorTest {

    @Test
    void cameraProtocolDependsOnTheHostAndDisabledCamerasNeedNoReference() {
        var disabled = new ru.rainedev.raine.config.Config.Camera(false, "https://example.org", "key",
                List.of("model"), null, "\0");
        assertTrue(ImageClient.configured(disabled).isEmpty());
        java.util.function.Function<String, java.util.Optional<ImageClient>> camera = url ->
                ImageClient.configured(new ru.rainedev.raine.config.Config.Camera(
                        true, url, "key", List.of("model"), null, null));
        assertInstanceOf(HordeClient.class, camera.apply("https://AIHORDE.NET/api/v2/").orElseThrow());
        assertInstanceOf(OpenAiImageClient.class, camera.apply("https://example.org/aihorde.net/").orElseThrow());
        assertTrue(camera.apply(null).isEmpty());
        assertTrue(camera.apply("bad address").isEmpty());
    }

    @TempDir Path dir;

    @Test
    void backgroundPhotoEndsWithAFileNotWithItsOwnLock() {
        // единственный боевой путь снимка — фоновый; он не должен спорить
        // за замок, который сам же и держит
        var prompts = new Prompts(dir.resolve("prompts"), new Config.Character("Yukiko", "Yuki"));
        ImageClient images = new ImageClient() {
            @Override public boolean isAvailable() { return true; }
            @Override public byte[] generate(String positive, String negative, int width, int height,
                                             double cfgScale, int steps) {
                throw new AssertionError("Shot subject must reach the image backend");
            }
            @Override public byte[] generate(String positive, String negative, int width, int height,
                                             double cfgScale, int steps, boolean selfInFrame) {
                return new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff};
            }
        };
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0,
                        Message.assistant("POSITIVE: a quiet room\nNEGATIVE: clutter"), "stop")), null);
            }
            @Override public String describeImage(String model, String system, String context, byte[] image) {
                return "VERDICT: OK";
            }
        };
        ImageGenerator camera = new ImageGenerator(images, model, prompts, dir.resolve("gallery"), "Yukiko", "test", 1);

        CompletableFuture<Object> outcome = new CompletableFuture<>();
        assertTrue(camera.takeInBackground(new ImageGenerator.Shot("At home", false, ""),
                outcome::complete, reason -> outcome.complete("failed: " + reason)));

        Object result = assertTimeout(java.time.Duration.ofSeconds(15), () -> outcome.get(10, TimeUnit.SECONDS));
        assertInstanceOf(Path.class, result, "фоновая съёмка обязана закончиться файлом");
        assertTrue(Files.isRegularFile((Path) result));
    }

    @Test
    void dimensionsAreRoundedToWhatModelsAccept() {
        assertEquals(768, HordeClient.sanitize(800), "размер должен быть кратен 64");
        assertEquals(1024, HordeClient.sanitize(1400), "крупные размеры требуют запаса очков вперёд");
        assertEquals(512, HordeClient.sanitize(100), "слишком мелкие модели рисуют плохо");
        assertEquals(0, HordeClient.sanitize(900) % 64);
        assertEquals(0, HordeClient.sanitize(1023) % 64);
    }

    @Test
    void keywordBackendGetsItsOwnCameraStyleForAnOffCameraScene() {
        var prompts = new Prompts(dir.resolve("prompts"), new Config.Character("Yukiko", "Yuki"));
        ImageClient images = new ImageClient() {
            @Override public boolean isAvailable() { return true; }
            @Override public boolean wantsKeywordPrompt() { return true; }
            @Override public byte[] generate(String positive, String negative, int width, int height,
                                             double cfgScale, int steps) {
                assertTrue(positive.startsWith("window, wet street, overcast light\n"), positive);
                assertTrue(positive.contains("candid smartphone photo, available light"), positive);
                assertTrue(positive.contains("Yukiko is behind the camera"), positive);
                assertFalse(positive.contains("What the camera resolves"), positive);
                assertFalse(positive.contains("same girl"), positive);
                return new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff};
            }
        };
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                assertTrue(system.contains("comma-separated tags"), system);
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0,
                        Message.assistant("POSITIVE: window, wet street, overcast light\nNEGATIVE:"), "stop")), null);
            }
            @Override public String describeImage(String model, String system, String context, byte[] image) {
                return "VERDICT: OK";
            }
        };
        var camera = new ImageGenerator(images, model, prompts, dir.resolve("gallery"), "Yukiko", "test", 1);

        assertTrue(Files.isRegularFile(camera.take(new ImageGenerator.Shot("View out the window", false, ""))));
    }

    @Test
    void withoutKeyGenerationIsNotOffered() {
        // инструмент, которым нельзя воспользоваться, обещает собеседнику несбыточное
        assertFalse(new HordeClient("https://example.org/", "", java.util.List.of("модель")).isAvailable());
        assertFalse(new HordeClient("https://example.org/", null, java.util.List.of("модель")).isAvailable());
        // без модели Horde отвечает 400 на каждую подачу — фича тоже не настроена
        assertFalse(new HordeClient("https://example.org/", "ключ", java.util.List.of()).isAvailable());
        assertTrue(new HordeClient("https://example.org/", "ключ", java.util.List.of("модель")).isAvailable());
    }

    @Test
    void secondPhotoIsRefusedWhileTheFirstIsStillBeingTaken() throws Exception {
        // очередь бывает занята десятками минут; не дождавшись, она запускала бы
        // вторую работу поверх первой — оба задания стоят очков, а нужен один снимок
        ImageGenerator camera = new ImageGenerator(
                new HordeClient("http://127.0.0.1:9/", "ключ", java.util.List.of("модель")),
                null, null, java.nio.file.Path.of("/tmp"), "Raine", "модель", 1);

        java.util.concurrent.CountDownLatch holding = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);

        boolean first = camera.takeInBackground("селфи",
                photo -> { },
                reason -> {
                    try {
                        holding.await();
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    finished.countDown();
                });

        assertTrue(first, "первая съёмка должна начаться");
        while (!camera.isBusy()) {
            Thread.sleep(5);
        }
        assertFalse(camera.takeInBackground("ещё селфи", photo -> { }, reason -> { }),
                "вторая съёмка поверх первой не запускается");

        holding.countDown();
        finished.await();
    }

    @Test
    void cameraIsFreeAgainAfterFailure() throws Exception {
        ImageGenerator camera = new ImageGenerator(
                new HordeClient("http://127.0.0.1:9/", "ключ", java.util.List.of("модель")),
                null, null, java.nio.file.Path.of("/tmp"), "Raine", "модель", 1);

        java.util.concurrent.CountDownLatch failed = new java.util.concurrent.CountDownLatch(1);
        camera.takeInBackground("селфи", photo -> { }, reason -> failed.countDown());
        failed.await();

        // неудача не должна запирать возможность снимать до перезапуска
        while (camera.isBusy()) {
            Thread.sleep(5);
        }
        assertTrue(camera.takeInBackground("ещё раз", photo -> { }, reason -> { }));
    }

    @Test
    void unreachableQueueFailsLoudlyInsteadOfHanging() throws Exception {
        // Порт 9 на фильтрующей сети может «висеть» до 30-секундного connect
        // timeout и упереться в @Timeout. Занимаем эфемерный порт и сразу
        // закрываем его: соединение гарантированно отвергается.
        int port;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        HordeClient horde = new HordeClient("http://127.0.0.1:" + port + "/", "test-key",
                java.util.List.of("модель"));

        var failure = assertThrows(IllegalStateException.class,
                () -> horde.generate("кошка", "", 768, 768, 5.0, 30));
        assertInstanceOf(java.io.IOException.class, failure.getCause());
    }

    @Test
    void incompletePromptMustNotStartImageGeneration() {
        var prompts = new Prompts(dir.resolve("prompts"), new Config.Character("Raine", "Raine"));
        ImageClient images = new ImageClient() {
            @Override public boolean isAvailable() { return true; }
            @Override public byte[] generate(String positive, String negative, int width, int height,
                                             double cfgScale, int steps) {
                throw new AssertionError("Оборванный запрос ушёл на генерацию");
            }
        };
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0,
                        Message.assistant("POSITIVE: rain outside the window"), "length")), null);
            }
            @Override public String describeImage(String model, String system, String context, byte[] image) {
                throw new AssertionError("Проверять нечего");
            }
        };
        var camera = new ImageGenerator(images, model, prompts, dir.resolve("gallery"), "Raine", "test", 1);
        var failure = assertThrows(IllegalStateException.class,
                () -> camera.take(new ImageGenerator.Shot("Rain outside the window", false, "")));
        assertTrue(failure.getMessage().contains("prompt"), failure::getMessage);
    }
}
