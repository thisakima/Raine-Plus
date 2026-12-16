package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import it.tdlight.jni.TdApi;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.prompt.Prompts;
import ru.rainedev.raine.phone.MessageFormatter;
import ru.rainedev.raine.vision.TelegramMedia;
import ru.rainedev.raine.vision.Vision;

/**
 * Нативное видео декодировалось дважды на один рендер: format() спрашивал
 * «нативное ли», ChatScreen забирал байты — каждый раз полный VideoFrames.sample.
 * Тот же объект сообщения обязан вычисляться один раз.
 */
class NativeImagesCacheTest {

    /** Скриптовый LLM: зрение не ходит в сеть, nativeAttachment работает локально. */
    private static final class SilentLlm implements LlmClient {
        @Override public String modelName() { return "test"; }
        @Override public ChatResponse chat(String s, List<Message> h, JsonNode t) {
            throw new UnsupportedOperationException();
        }
        @Override public double[] embedding(String input) { return new double[] {1}; }
        @Override public String describeImage(String m, String s, String c, byte[] i) { return ""; }
    }

    /** Фейковый TDLib: DownloadFile отдаёт заранее записанный файл и считает вызовы. */
    private static final class FakeTdlib implements Telegram.Requests {
        final AtomicInteger downloads = new AtomicInteger();
        private final Path file;
        FakeTdlib(Path file) { this.file = file; }
        @Override @SuppressWarnings("unchecked")
        public <T extends TdApi.Object> CompletableFuture<T> send(TdApi.Function<T> request) {
            if (request instanceof TdApi.DownloadFile) {
                downloads.incrementAndGet();
                TdApi.File f = new TdApi.File();
                f.local = new TdApi.LocalFile();
                f.local.path = file.toAbsolutePath().toString();
                // download() отличает готовый файл от частичного по этому флагу
                f.local.isDownloadingCompleted = true;
                return CompletableFuture.completedFuture((T) f);
            }
            if (request instanceof TdApi.GetUser u) {
                TdApi.User user = new TdApi.User();
                user.id = u.userId;
                return CompletableFuture.completedFuture((T) user);
            }
            return CompletableFuture.failedFuture(new IllegalStateException("не поддержан: "
                    + request.getClass().getSimpleName()));
        }
    }

    private static byte[] jpegBytes() throws Exception {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        var out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", out);
        // повторяем, пока не наберётся минимум для isImage+MIN_IMAGE_BYTES (512)
        byte[] base = out.toByteArray();
        byte[] big = new byte[Math.max(2048, base.length)];
        System.arraycopy(base, 0, big, 0, base.length);
        return big;
    }

    private static TdApi.Message photoMessage() {
        TdApi.Message m = new TdApi.Message();
        m.id = 42L;
        m.chatId = 5L;
        m.date = 1_780_000_000;
        m.senderId = new TdApi.MessageSenderUser(100L);
        TdApi.MessagePhoto content = new TdApi.MessagePhoto();
        content.photo = new TdApi.Photo();
        TdApi.PhotoSize size = new TdApi.PhotoSize();
        size.photo = new TdApi.File();
        size.photo.id = 7;
        content.photo.sizes = new TdApi.PhotoSize[] {size};
        m.content = content;
        return m;
    }

    @Test
    void sameMessageObjectDecodesNativeImagesOnce(@TempDir Path dir) throws Exception {
        Path image = dir.resolve("photo.jpg");
        Files.write(image, jpegBytes());
        var fake = new FakeTdlib(image);
        var me = new TdApi.User(); me.id = 1L;
        var delivery = new TelegramDelivery(null, Clock.systemUTC(), Duration.ofMillis(5), Duration.ZERO);
        delivery.connection(true);
        Telegram telegram = new Telegram(fake, CompletableFuture.completedFuture(me), "Raine", delivery);
        Vision vision = new Vision(new SilentLlm(),
                new Prompts(dir.resolve("prompts"), new Config.Character("Raine", "", "@r", "")),
                dir.resolve("cache"), "main", "cheap", "Raine", true);
        TelegramMedia media = new TelegramMedia(telegram, vision, List::of);
        MessageFormatter formatter = new MessageFormatter(id -> "John",
                MessageFormatter.ReplyLookup.NONE, media);

        TdApi.Message message = photoMessage();
        // дважды — как format() + ChatScreen в одном рендере
        var first = formatter.nativeImages(message);
        var second = formatter.nativeImages(message);

        assertEquals(1, first.size(), "фото даёт одно нативное вложение");
        assertEquals(first, second);
        assertEquals(1, fake.downloads.get(),
                "второй запрос того же объекта обязан браться из кэша, а не скачиваться заново");
    }

    @Test
    void differentMessageObjectsAreNotShared(@TempDir Path dir) throws Exception {
        // ключ кэша — сам объект: новый fetch того же id даст другой экземпляр
        // и честно пересчитается (файл мог смениться)
        Path image = dir.resolve("photo.jpg");
        Files.write(image, jpegBytes());
        var fake = new FakeTdlib(image);
        var me = new TdApi.User(); me.id = 1L;
        var delivery = new TelegramDelivery(null, Clock.systemUTC(), Duration.ofMillis(5), Duration.ZERO);
        delivery.connection(true);
        Telegram telegram = new Telegram(fake, CompletableFuture.completedFuture(me), "Raine", delivery);
        Vision vision = new Vision(new SilentLlm(),
                new Prompts(dir.resolve("prompts"), new Config.Character("Raine", "", "@r", "")),
                dir.resolve("cache"), "main", "cheap", "Raine", true);
        TelegramMedia media = new TelegramMedia(telegram, vision, List::of);
        MessageFormatter formatter = new MessageFormatter(id -> "John",
                MessageFormatter.ReplyLookup.NONE, media);

        formatter.nativeImages(photoMessage());
        formatter.nativeImages(photoMessage());
        assertEquals(2, fake.downloads.get(), "разные объекты — разные вычисления");
        assertNotNull(formatter.nativeImages(photoMessage()));
        assertEquals(3, fake.downloads.get(), "третий другой объект — третье скачивание");
    }
}
