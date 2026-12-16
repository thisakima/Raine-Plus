package ru.rainedev.raine.vision;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Уменьшает картинку перед отправкой модели.
 * <p>
 * Смотрит она всё равно на уменьшенное, а платится за каждый байт: снимок
 * с телефона на четыре тысячи точек по стороне в base64 — это мегабайты
 * впустую и заметно более медленный ответ.
 */
public final class Downscale {

    private static final Logger log = LoggerFactory.getLogger(Downscale.class);

    /** Сторона, до которой ужимается всё, что уходит смотреть. */
    public static final int MAX_SIDE = 672;

    private Downscale() {}

    /**
     * Потолок пикселей при декодировании: decompression-бомба иначе выделяет
     * растр в гигабайты ещё до того, как мы посмотрим на размеры.
     */
    private static final long MAX_PIXELS = 100_000_000L;

    /** @return уменьшенный JPEG или исходные байты, если картинка не разобралась */
    public static byte[] toFit(byte[] image, int maxSide) {
        if (image == null || maxSide < 1) return image;
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(image))) {
            // Один и тот же декодер проверяет размеры и читает растр,
            // в том числе для TIFF и форматов из сторонних ImageIO-провайдеров.
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                return image;
            }
            BufferedImage source;
            int width;
            int height;
            var reader = readers.next();
            try {
                input.seek(0);
                reader.setInput(input, true, true);
                width = reader.getWidth(0);
                height = reader.getHeight(0);
                if ((long) width * height > MAX_PIXELS) {
                    log.warn("Картинка {}×{} превышает предел размера", width, height);
                    return placeholder();
                }
                if (width <= maxSide && height <= maxSide) {
                    return image;
                }
                source = reader.read(0);
            } finally {
                reader.dispose();
            }
            double scale = Math.min(maxSide / (double) width, maxSide / (double) height);
            int newWidth = Math.max(1, (int) (width * scale));
            int newHeight = Math.max(1, (int) (height * scale));

            BufferedImage resized = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = resized.createGraphics();
            try {
                graphics.drawImage(source, 0, 0, newWidth, newHeight, null);
            } finally {
                graphics.dispose();
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            // write возвращает false, если подходящего писателя нет: пустой
            // массив ушёл бы модели как «картинка», и шлюз ответил бы 400
            if (!ImageIO.write(resized, "jpg", out) || out.size() == 0) {
                log.debug("JPEG-писателя нет — отправляю исходные байты");
                return image;
            }
            log.debug("Картинка ужата с {}×{} до {}×{}", width, height, newWidth, newHeight);
            return out.toByteArray();
        } catch (Exception e) {
            // формат может оказаться незнакомым — тогда отправляем как есть
            log.debug("Картинку не уменьшить: {}", e.getMessage());
            return image;
        }
    }

    public static byte[] toFit(byte[] image) {
        return toFit(image, MAX_SIDE);
    }

    /**
     * Безопасная заглушка вместо гигантского оригинала: 1×1 JPEG. Возвращать
     * исходные байты после отказа декодировать было ошибкой — вызывающий
     * (Vision.fit) шлёт результат модели зрения как есть, и «бомба» уезжала
     * в провайдера целиком, а то и роняла процесс на декодировании ниже.
     */
    private static byte[] placeholder() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            BufferedImage one = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
            if (ImageIO.write(one, "jpg", out) && out.size() > 0) {
                return out.toByteArray();
            }
        } catch (Exception ignored) {
            // нет писателя — ниже пустой массив, его модель отклонит честно
        }
        return new byte[0];
    }
}
