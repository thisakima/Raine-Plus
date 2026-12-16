package ru.rainedev.raine.image;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.prompt.Prompts;

class PhotoContinuityTest {
    @TempDir Path dir;

    @Test
    void onlyAnExplicitChangeReplacesSavedClothesAndAccessories() {
        Path file = dir.resolve("outfit.json");
        var first = new OutfitStore(file, day("2026-11-24"));
        assertTrue(first.current().isEmpty());
        var college = first.change("cream knit cardigan and plaid skirt", "black bow, no glasses");

        var restarted = new OutfitStore(file, day("2026-11-25"));
        assertEquals(college, restarted.current().orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> restarted.change(" ", "none"));
        assertEquals(college, restarted.current().orElseThrow());

        var home = restarted.change("dark hoodie and jeans", "none");
        assertEquals(home, first.current().orElseThrow());
        assertNotEquals(college.description(), home.description());
    }

    @Test
    void separateShotsAndRetakesUseTheSavedOutfitUntilItChanges() {
        var prompts = new Prompts(dir.resolve("prompts"), new Config.Character("Yukiko", "Yuki"));
        var inputs = new ArrayList<String>();
        var frames = new ArrayList<Boolean>();
        var reviews = new ArrayList<String>();
        var engineerRequests = new ArrayList<String>();
        ImageClient images = new ImageClient() {
            @Override public boolean isAvailable() { return true; }
            @Override public byte[] generate(String positive, String negative, int w, int h, double cfg, int steps) {
                throw new AssertionError("Shot subject must reach the image backend");
            }
            @Override public byte[] generate(String positive, String negative, int w, int h, double cfg, int steps,
                                             boolean self) {
                inputs.add(positive);
                frames.add(self);
                assertEquals(768, w);
                assertEquals(1024, h);
                return new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff};
            }
            // edit-запрос с референсом: лицо модели несёт картинка, а не текст
            @Override public boolean usesReference(boolean self) { return self; }
        };
        LlmClient model = new LlmClient() {
            private int scene, review;
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                engineerRequests.add(history.getLast().content());
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0,
                        Message.assistant("POSITIVE: scene " + ++scene + "\nNEGATIVE: clutter"), "stop")), null);
            }
            @Override public String describeImage(String model, String system, String context, byte[] image) {
                reviews.add(context);
                if (++review == 1) {
                    assertTrue(context.contains("black bow, no glasses"));
                    return "VERDICT: REJECT\nFEEDBACK: different accessories";
                }
                return "VERDICT: OK";
            }
        };

        var camera = new ImageGenerator(images, model, prompts, dir.resolve("gallery"), "Yukiko", "test", 2);
        var wardrobe = new OutfitStore(dir.resolve("outfit.json"));
        var college = wardrobe.change("cream cardigan and plaid skirt", "black bow, no glasses");
        camera.take(new ImageGenerator.Shot("By the classroom window", true, college.description()));
        camera.take(new ImageGenerator.Shot("In the college hallway", true, wardrobe.current().orElseThrow().description()));
        var home = wardrobe.change("dark hoodie and jeans", "none");
        camera.take(new ImageGenerator.Shot("At home", true, home.description()));
        camera.take(new ImageGenerator.Shot("The view through the window", false, ""));

        assertEquals(List.of(true, true, true, true, false), frames);
        assertTrue(engineerRequests.get(1).contains("Previous prompt:\nPOSITIVE: scene 1\nNEGATIVE: clutter"));
        assertTrue(engineerRequests.get(1).contains("Previous attempt was rejected: different accessories"));
        String anchor = prompts.load("photo_style.md").split("# Style anchor", 2)[1].strip();
        // Сцена теперь первой, якорь стиля — в хвосте фиксированного блока:
        // длинная простыня в начале тянула кадр в «ИИ», ручной запрос так не делает
        assertTrue(inputs.stream().allMatch(prompt -> prompt.contains(anchor)));
        // Идентичность в запросе теперь коротким ядром, а не дословным файлом:
        // референс несёт лицо, текст — только «та же девушка + outfit»
        for (int i = 0; i < 3; i++) {
            assertTrue(inputs.get(i).contains("Same girl as the reference"));
            assertTrue(inputs.get(i).contains(college.description()));
        }
        assertNotEquals(inputs.get(0), inputs.get(1));
        assertTrue(inputs.get(3).contains("Same girl as the reference"));
        assertTrue(inputs.get(3).contains(home.description()));
        assertFalse(inputs.get(3).contains(college.description()));
        assertFalse(inputs.getLast().contains("Same girl as the reference"));
        assertFalse(inputs.getLast().contains(home.description()));

        // Хвост детализации идёт последним блоком — там он весит больше всего.
        // Вид без неё хвоста не получает: он звал бы её лицо и обувь в кадр,
        // где её быть не должно
        String tail = ImageGeneratorTestSupport.detailTail();
        for (int i = 0; i < 4; i++) {
            assertTrue(inputs.get(i).endsWith(tail), "хвост должен быть последним блоком, снимок " + i);
        }
        assertFalse(inputs.getLast().contains(tail), "вид без неё хвост не получает");

        // Проверяющий видит только готовый кадр, без референса: черты лица и
        // волос нужны ему словами, иначе «другая девушка» не с чем сравнить
        String identity = prompts.load("photo_identity.md").strip();
        assertFalse(inputs.get(0).contains(identity), "рисующей модели референс несёт лицо, текст не нужен");
        assertEquals(5, reviews.size(), "забракованный снимок и пересъём — это два просмотра");
        for (int i = 0; i < 4; i++) {
            assertTrue(reviews.get(i).contains(identity), "контролю нужны её черты, просмотр " + i);
        }
        assertFalse(reviews.getLast().contains(identity), "вид без неё — черты ни к чему");
    }

    @Test
    void withoutAReferenceTheBackendGetsHerFaceInWords() {
        var prompts = new Prompts(dir.resolve("prompts"), new Config.Character("Yukiko", "Yuki"));
        String identity = prompts.load("photo_identity.md").strip();
        var inputs = new ArrayList<String>();
        var reviews = new ArrayList<String>();
        ImageClient images = new ImageClient() {
            @Override public boolean isAvailable() { return true; }
            @Override public byte[] generate(String positive, String negative, int w, int h, double cfg, int steps) {
                throw new AssertionError("Shot subject must reach the image backend");
            }
            @Override public byte[] generate(String positive, String negative, int w, int h, double cfg, int steps,
                                             boolean self) {
                inputs.add(positive);
                return new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff};
            }
            // Horde и шлюз без camera_reference_image: референса нет
        };
        LlmClient model = new LlmClient() {
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0,
                        Message.assistant("POSITIVE: a quiet room\nNEGATIVE: clutter"), "stop")), null);
            }
            @Override public String describeImage(String model, String system, String context, byte[] image) {
                reviews.add(context);
                return "VERDICT: OK";
            }
        };
        var camera = new ImageGenerator(images, model, prompts, dir.resolve("gallery"), "Yukiko", "test", 2);
        var outfit = new OutfitStore(dir.resolve("outfit.json"))
                .change("cream cardigan and plaid skirt", "black bow").description();
        camera.take(new ImageGenerator.Shot("By the window", true, outfit));
        camera.take(new ImageGenerator.Shot("The view through the window", false, ""));

        // она в кадре: без референса облик — словами, и никаких отсылок
        // к референсу, которого модели не присылают
        assertTrue(inputs.getFirst().contains("Fixed identity of Yukiko: " + identity), inputs.getFirst());
        assertFalse(inputs.getFirst().contains("Same girl as the reference"));
        assertTrue(inputs.getFirst().contains(outfit));
        // вид без неё: ни черт лица, ни одежды
        assertFalse(inputs.getLast().contains(identity));
        assertFalse(inputs.getLast().contains(outfit));
        // контроль и здесь видит её черты — ровно один раз
        assertTrue(reviews.getFirst().contains(identity));
        assertEquals(reviews.getFirst().indexOf(identity), reviews.getFirst().lastIndexOf(identity),
                "облик не должен задваиваться");
        assertFalse(reviews.getLast().contains(identity));

        String tail = ImageGeneratorTestSupport.detailTail();
        assertTrue(inputs.getFirst().endsWith(tail), "хвост идёт последним и без референса");
        assertFalse(inputs.getLast().contains(tail));
    }

    @Test
    void configuredReferenceIsOnlySentToEditsForShotsWithTheCharacter() throws Exception {
        Path file = dir.resolve("reference.png");
        // магические байты PNG: теперь подлинность файла проверяется по ним
        Files.write(file, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        var client = new OpenAiImageClient("https://example.invalid/v1", "test", List.of("image-model"), file);
        var portrait = client.buildRequest("portrait", "1024x1536", true);
        assertEquals("/v1/images/edits", portrait.uri().getPath());
        assertTrue(portrait.headers().firstValue("Content-Type").orElseThrow().startsWith("multipart/form-data;"));
        var scenery = client.buildRequest("scenery", "1024x1536", false);
        assertEquals("/v1/images/generations", scenery.uri().getPath());
        assertEquals("application/json", scenery.headers().firstValue("Content-Type").orElseThrow());

        // и промпт строится по тому же правилу: есть ли у модели референс
        assertTrue(client.usesReference(true), "она в кадре и референс настроен");
        assertFalse(client.usesReference(false), "вид без неё референс не получает");
        var noReference = new OpenAiImageClient("https://example.invalid/v1", "test", List.of("image-model"));
        assertFalse(noReference.usesReference(true), "без camera_reference_image референса нет — облик нужен словами");
    }

    @Test
    void referenceKeepsItsRealFormatInTheMultipartBody() throws Exception {
        // шлюз разбирает часть multipart по объявленному типу: JPEG с ярлыком
        // image/png может быть отвергнут как «не картинка»
        Path jpeg = dir.resolve("reference.jpg");
        Files.write(jpeg, new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0});
        var client = new OpenAiImageClient("https://example.invalid/v1", "test", List.of("image-model"), jpeg);
        String body = new String(bodyOf(client.buildRequest("portrait", "1024x1536", true)),
                java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(body.contains("Content-Type: image/jpeg\r\n"), "JPEG-референс обязан уходить как image/jpeg");
        assertTrue(body.contains("filename=\"reference.jpg\""));

        Path png = dir.resolve("reference.png");
        Files.write(png, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        var pngClient = new OpenAiImageClient("https://example.invalid/v1", "test", List.of("image-model"), png);
        String pngBody = new String(bodyOf(pngClient.buildRequest("portrait", "1024x1536", true)),
                java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(pngBody.contains("Content-Type: image/png\r\n"));
        assertTrue(pngBody.contains("filename=\"reference.png\""));
    }

    /** Тело запроса целиком: multipart собирается вручную, и проверять надо ровно его. */
    private static byte[] bodyOf(java.net.http.HttpRequest request) throws Exception {
        var collected = java.net.http.HttpResponse.BodySubscribers.ofByteArray();
        request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
                collected.onSubscribe(subscription);
            }
            @Override public void onNext(java.nio.ByteBuffer buffer) { collected.onNext(List.of(buffer)); }
            @Override public void onError(Throwable error) { collected.onError(error); }
            @Override public void onComplete() { collected.onComplete(); }
        });
        return collected.getBody().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static Clock day(String date) {
        return Clock.fixed(Instant.parse(date + "T12:00:00Z"), ZoneOffset.UTC);
    }
}
