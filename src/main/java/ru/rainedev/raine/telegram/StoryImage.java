package ru.rainedev.raine.telegram;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Подготовка фото под вертикальный холст истории 9:16.
 * <p>
 * Истории в Telegram — вертикальные. Квадратное или горизонтальное фото,
 * отданное как есть, клиент растягивает на весь экран, и лицо едет вверх.
 * Поэтому кадр вписывается по меньшей стороне, а пустые края заливаются
 * чёрным — ровно как у видео в {@link StoryVideo}.
 * <p>
 * Если фото уже нужных пропорций, оно уходит без перекодирования: лишняя
 * обработка только портит качество.
 */
final class StoryImage {

    private static final Logger log = LoggerFactory.getLogger(StoryImage.class);

    private static final int STORY_WIDTH = 720;
    private static final int STORY_HEIGHT = 1280;

    /** Допуск по пропорции: 9:16 — это 0.5625, небольшое расхождение не в счёт. */
    private static final double ASPECT_TOLERANCE = 0.01;

    record Prepared(Path path, boolean temporary) {}

    static Prepared prepare(Path source) {
        Integer width = probe(source, "width");
        Integer height = probe(source, "height");
        if (width != null && height != null && height > 0) {
            double aspect = (double) width / height;
            double target = (double) STORY_WIDTH / STORY_HEIGHT;
            if (Math.abs(aspect - target) <= ASPECT_TOLERANCE) {
                // уже вертикальное — перекодировать нечего
                return new Prepared(source, false);
            }
        }

        Path output = null;
        Process ffmpeg = null;
        try {
            output = Files.createTempFile("yukiko-story-", ".jpg");
            ffmpeg = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-y",
                    "-i", source.toAbsolutePath().toString(),
                    "-vf", "scale=" + STORY_WIDTH + ":" + STORY_HEIGHT
                            + ":force_original_aspect_ratio=decrease:force_divisible_by=2,"
                            + "pad=" + STORY_WIDTH + ":" + STORY_HEIGHT + ":(ow-iw)/2:(oh-ih)/2:black",
                    "-frames:v", "1", "-q:v", "2", output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!ffmpeg.waitFor(60, TimeUnit.SECONDS)) {
                ffmpeg.destroyForcibly();
                throw new IllegalStateException("Photo preparation timed out");
            }
            if (ffmpeg.exitValue() != 0) throw new IllegalStateException("ffmpeg could not prepare the photo");
            return new Prepared(output, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            delete(output);
            throw new IllegalStateException("Photo preparation interrupted", e);
        } catch (IOException | RuntimeException e) {
            delete(output);
            // без обработки история всё равно опубликуется: Telegram сам
            // впишет фото, просто края могут остаться без чёрной заливки
            log.warn("Фото для истории не подготовлено, отдаю как есть: {}", e.getMessage());
            return new Prepared(source, false);
        } finally {
            // interrupt в waitFor оставлял ffmpeg живым — гасим его
            try { if (ffmpeg != null && ffmpeg.isAlive()) ffmpeg.destroyForcibly(); } catch (Exception ignored) {}
        }
    }

    /** Ширина или высота первого видеопотока/картинки; null — не узнали. */
    private static Integer probe(Path source, String field) {
        Process probe = null;
        try {
            probe = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=" + field, "-of", "default=noprint_wrappers=1:nokey=1",
                    source.toAbsolutePath().toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            // Сначала ждём выхода, потом читаем. Наоборот было хуже: readAllBytes
            // ждёт EOF без таймаута, и зависший ffprobe вешал поток навсегда —
            // до проверки waitFor(10 c) дело не доходило. Вывод ffprobe мал и
            // в буфер пайпа помещается, так что ждать безопасно.
            if (!probe.waitFor(10, TimeUnit.SECONDS)) {
                probe.destroyForcibly();
                // стрим процесса не бросаем: без close() fd оставался открытым
                probe.getInputStream().close();
                return null;
            }
            String value;
            // поток процесса — тоже ресурс: без close() каждый снимок оставлял
            // открытый fd до сборки мусора
            try (var out = probe.getInputStream()) {
                value = new String(out.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII).strip();
            }
            if (probe.exitValue() != 0) return null;
            return value.isEmpty() ? null : Integer.valueOf(value);
        } catch (IOException | RuntimeException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            // interrupt внутри waitFor мог оставить процесс живым — не бросаем
            try { if (probe != null && probe.isAlive()) probe.destroyForcibly(); } catch (Exception ignored) {}
        }
    }

    static void delete(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); } catch (IOException ignored) { }
    }

    private StoryImage() {}
}
