package ru.rainedev.raine.vision;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import org.jcodec.api.FrameGrab;
import org.jcodec.common.io.NIOUtils;
import org.jcodec.scale.AWTUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Разбирает видео на кадры с отметками времени.
 * <p>
 * Кадр в секунду, но не больше шестнадцати на всё видео: реже — и движение
 * теряется, чаще — платим за одно и то же. Минутный ролик от этого сжимается,
 * но остаётся видно, что было в начале, а что в конце.
 */
public final class VideoFrames {

    private static final Logger log = LoggerFactory.getLogger(VideoFrames.class);

    /** Не чаще одного кадра в секунду. */
    private static final double MIN_STEP_SECONDS = 1.0;

    /** И не больше этого числа на всё видео, каким бы длинным оно ни было. */
    private static final int MAX_FRAMES = 16;

    /** Больше модели всё равно не нужно. */
    private static final int MAX_SIDE = 512;

    /**
     * Дольше этого разбор не идёт ни при каких условиях. Как у VideoAudio:
     * jcodec на битом/притворяющемся видео способен уйти в вечный цикл, и без
     * сторожа поток с кадрами висел бы навсегда, держа ход и поток пула.
     */
    private static final int TIMEOUT_SECONDS = 60;

    /**
     * Один кадр и промежуток, который он представляет.
     *
     * @param from секунда, на которой кадр снят
     * @param to   до какой секунды он «держится»
     */
    public record Frame(double from, double to, byte[] jpeg) {}

    private VideoFrames() {}

    /** @return кадры от начала к концу; пусто, если формат не поддался разбору */
    public static List<Frame> sample(Path video) {
        // разбор — в отдельном демон-потоке со сторожем по времени, как звук
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "video-frames");
            thread.setDaemon(true);
            return thread;
        });
        var pending = worker.submit(() -> sampleNow(video));
        try {
            return pending.get(TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            pending.cancel(true);
            log.debug("Разбор кадров не уложился в {} с — смотреть не будем", TIMEOUT_SECONDS);
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.cancel(true);
            return List.of();
        } catch (Exception e) {
            log.debug("Видео не разобралось: {}", e.getMessage());
            return List.of();
        } finally {
            worker.shutdownNow();
        }
    }

    private static List<Frame> sampleNow(Path video) {
        List<Frame> frames = new ArrayList<>();
        try (var channel = NIOUtils.readableChannel(video.toFile())) {
            FrameGrab grab = FrameGrab.createFrameGrab(channel);
            double duration = grab.getVideoTrack() == null || grab.getVideoTrack().getMeta() == null
                    ? 0.0 : grab.getVideoTrack().getMeta().getTotalDuration();
            int count = countFor(duration);

            for (int i = 0; i < count; i++) {
                // отменённый разбор не должен продолжать жечь CPU: jcodec
                // прерывание не проверяет, поэтому выходим между кадрами
                if (Thread.currentThread().isInterrupted()) {
                    log.debug("Разбор кадров прерван на {} с", i);
                    break;
                }
                // точка — СЕРЕДИНА сегмента, как и обещает Frame: при выборке
                // с левого края последний кадр брался за duration/count до конца,
                // и хвост ролика (для 60 с — почти 4 с) не видел никто
                double at = duration * (i + 0.5) / count;
                double until = duration * (i + 1) / count;
                grab.seekToSecondPrecise(at);
                // С метаданными, а не сырой кадр: портретные видео с телефона
                // хранят поворот в tkhd, и без него кадр лежит на боку —
                // зрение читает подписи повёрнутыми на 90°.
                var nativeFrame = grab.getNativeFrameWithMetadata();
                if (nativeFrame == null || nativeFrame.getPicture() == null) {
                    log.debug("Кадр на {} с не декодировался", at);
                    continue;
                }
                BufferedImage frame = AWTUtil.toBufferedImage(
                        nativeFrame.getPicture(), nativeFrame.getOrientation());
                if (frame == null) {
                    log.debug("Кадр на {} с не декодировался", at);
                    continue;
                }
                frames.add(new Frame(at, until, toJpeg(fit(frame))));
            }
        } catch (Exception e) {
            // формат может оказаться неподдерживаемым — это не повод ломать разговор
            log.debug("Видео не разобралось: {}", e.getMessage());
        }
        return frames;
    }

    static int countFor(double durationSeconds) {
        if (durationSeconds <= 0) {
            return 1;
        }
        return (int) Math.clamp(Math.ceil(durationSeconds / MIN_STEP_SECONDS), 1, MAX_FRAMES);
    }

    /** Отметка времени в привычном виде: 0:07, 1:23. */
    public static String timestamp(double seconds) {
        int whole = (int) Math.round(seconds);
        return "%d:%02d".formatted(whole / 60, whole % 60);
    }

    private static BufferedImage fit(BufferedImage frame) {
        int width = frame.getWidth();
        int height = frame.getHeight();
        if (width <= MAX_SIDE && height <= MAX_SIDE) {
            return frame;
        }
        double scale = Math.min(MAX_SIDE / (double) width, MAX_SIDE / (double) height);
        int newWidth = Math.max(1, (int) (width * scale));
        int newHeight = Math.max(1, (int) (height * scale));
        BufferedImage resized = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = resized.createGraphics();
        graphics.drawImage(frame, 0, 0, newWidth, newHeight, null);
        graphics.dispose();
        return resized;
    }

    private static byte[] toJpeg(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }
}
