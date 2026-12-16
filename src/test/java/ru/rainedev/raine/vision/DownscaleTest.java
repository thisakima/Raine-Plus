package ru.rainedev.raine.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.prompt.Prompts;

/**
 * Регрессия бомбы: картинка с числом пикселей за потолком декодироваться не
 * должна — но и оригинал возвращать нельзя: вызывающий шлёт результат модели
 * зрения как есть, и «бомба» уезжала бы в провайдера целиком.
 */
class DownscaleTest {

    @Test
    void pixelBombIsReplacedByTinyPlaceholder() throws Exception {
        // 15000x15000 = 225M пикселей > MAX_PIXELS (100M): заголовок PNG честный,
        // растр не декодируется. Раньше toFit возвращал исходные байты как есть.
        byte[] bomb = pngWithHeader(15000, 15000);
        byte[] fitted = Downscale.toFit(bomb);
        assertNotNull(fitted);
        // заглушка — JPEG 1x1: сотни байт, а не растр бомбы и не её заголовок.
        // Сравнение длин с bomb бессмысленно (заголовок-конструкт короче JPEG),
        // проверяем сам факт подмены: SOI и геометрию 1x1 ниже.
        assertTrue(fitted.length >= 3 && (fitted[0] & 0xFF) == 0xFF && (fitted[1] & 0xFF) == 0xD8,
                "бомба заменена JPEG-заглушкой: " + fitted.length + " байт");
        // заглушка — настоящий маленький JPEG, модель его примет как картинку
        BufferedImage decoded = ImageIO.read(new java.io.ByteArrayInputStream(fitted));
        assertNotNull(decoded, "заглушка обязана читаться как картинка");
        assertEquals(1, decoded.getWidth());
        assertEquals(1, decoded.getHeight());
    }

    @ParameterizedTest
    @ValueSource(strings = {"png", "tiff"})
    void ordinaryImageStillPassesThroughFit(String format) throws IOException {
        // маленькая настоящая картинка не режется до заглушки: путь fit живой
        BufferedImage img = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, format, out));
        byte[] fitted = Downscale.toFit(out.toByteArray());
        BufferedImage decoded = ImageIO.read(new java.io.ByteArrayInputStream(fitted));
        assertNotNull(decoded);
        // 800×600 при пределе 672 — ровно 672×504. Одного «<= MAX_SIDE» мало:
        // заглушка 1×1 тоже проходит такую проверку.
        assertEquals(672, decoded.getWidth(), "ширина ужата ровно до MAX_SIDE");
        assertEquals(504, decoded.getHeight(), "высота сохранила пропорции");
    }

    /** PNG только с заголовком (IHDR с честной геометрией), без растра.
     *  CRC честный: PNG-ридер без него поток валидным не считает и
     *  getWidth(0) не отдаёт (проверено пробой на JDK 25). */
    private static byte[] pngWithHeader(int width, int height) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        byte[] ihdr = new byte[13];
        ihdr[0] = (byte) (width >>> 24); ihdr[1] = (byte) (width >>> 16);
        ihdr[2] = (byte) (width >>> 8); ihdr[3] = (byte) width;
        ihdr[4] = (byte) (height >>> 24); ihdr[5] = (byte) (height >>> 16);
        ihdr[6] = (byte) (height >>> 8); ihdr[7] = (byte) height;
        ihdr[8] = 8;  // bit depth
        ihdr[9] = 2;  // color type truecolor
        out.write(chunk("IHDR", ihdr));
        out.write(chunk("IEND", new byte[0]));
        return out.toByteArray();
    }

    private static byte[] chunk(String type, byte[] data) throws Exception {
        ByteArrayOutputStream c = new ByteArrayOutputStream();
        c.write((data.length >>> 24) & 0xFF); c.write((data.length >>> 16) & 0xFF);
        c.write((data.length >>> 8) & 0xFF); c.write(data.length & 0xFF);
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        c.write(t);
        c.write(data);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(t);
        crc.update(data);
        long v = crc.getValue();
        c.write((int) (v >>> 24) & 0xFF); c.write((int) (v >>> 16) & 0xFF);
        c.write((int) (v >>> 8) & 0xFF); c.write((int) v & 0xFF);
        return c.toByteArray();
    }

    /** Vision на заглушке не падает: fit() возвращает валидный JPEG. */
    @Test
    void visionHandlesBombFileWithoutAskingModelWithOriginal(@TempDir Path dir) throws Exception {
        // Файл-бомба на диске: Vision.describe читает его (размер мал — только
        // заголовок), Downscale заменяет заглушкой, модель видит 1x1, а не 225M.
        // Проверяем именно контракт toFit — размер результата, а не ответ модели:
        // заглушка обязана быть валидной картинкой, иначе describeImage получит
        // мусор и вернёт отказ вместо описания.
        Path file = dir.resolve("bomb.png");
        Files.write(file, pngWithHeader(15000, 15000));
        byte[] fitted = Downscale.toFit(Files.readAllBytes(file));
        assertTrue(fitted.length < 10_000, "заглушка мала: " + fitted.length);
        assertTrue(fitted.length >= 3 && (fitted[0] & 0xFF) == 0xFF && (fitted[1] & 0xFF) == 0xD8,
                "заглушка — JPEG (SOI), модель её примет");
    }
}
