package ru.rainedev.raine.telegram;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Prepare a vertical story canvas without stretching the source picture. */
final class StoryVideo {
    record Prepared(Path path, double duration) {}

    static Prepared prepare(Path source) {
        Path output = null;
        Process ffmpeg = null;
        Process probe = null;
        try {
            output = Files.createTempFile("yukiko-story-", ".mp4");
            ffmpeg = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-y",
                    "-i", source.toAbsolutePath().toString(),
                    // Без обязательной видеодорожки ffmpeg успешно создаёт
                    // MP4 из одной песни. V исключает встроенную обложку альбома.
                    "-map", "0:V:0", "-map", "0:a:0?",
                    "-vf", "scale=720:1280:force_original_aspect_ratio=decrease:force_divisible_by=2,"
                            + "pad=720:1280:(ow-iw)/2:(oh-ih)/2:black,setsar=1",
                    // Telegram не принимает видеоисторию длиннее 60 секунд
                    // (TDLib: «Invalid video duration specified»): обрезаем здесь
                    "-t", "60",
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-movflags", "+faststart", output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!ffmpeg.waitFor(120, TimeUnit.SECONDS)) {
                ffmpeg.destroyForcibly();
                throw new IllegalStateException("Video preparation timed out");
            }
            if (ffmpeg.exitValue() != 0) throw new IllegalStateException("ffmpeg could not prepare the video");
            probe = new ProcessBuilder("ffprobe", "-v", "error", "-show_entries",
                    "format=duration", "-of", "json", output.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!probe.waitFor(10, TimeUnit.SECONDS)) {
                probe.destroyForcibly();
                probe.getInputStream().close();
                throw new IllegalStateException("Video duration check timed out");
            }
            // читаем после выхода: readTree ждёт EOF без таймаута и на зависшем
            // ffprobe висел бы вечно. Поток закрываем явно — это fd процесса.
            double duration;
            try (var out = probe.getInputStream()) {
                duration = new ObjectMapper().readTree(out)
                        .path("format").path("duration").asDouble(0);
            }
            if (probe.exitValue() != 0 || !Double.isFinite(duration) || duration <= 0) {
                throw new IllegalStateException("Could not determine prepared video duration");
            }
            if (duration > 61.0) {
                // -t 60 не срезал ролик: TDLib всё равно ответит
                // «Invalid video duration specified».
                throw new IllegalStateException("Prepared video is longer than 60 s (" + duration + ")");
            }
            // Контейнер после -t 60 бывает 60.0xx, а TDLib строго проверяет
            // duration > 60.0 — клампим к лимиту.
            return new Prepared(output, Math.min(60.0, duration));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            delete(output);
            throw new IllegalStateException("Video preparation interrupted", e);
        } catch (IOException | RuntimeException e) {
            delete(output);
            throw new IllegalStateException("Could not prepare video story: " + e.getMessage(), e);
        } finally {
            // interrupt в waitFor оставлял процесс живым — гасим оба
            try { if (ffmpeg != null && ffmpeg.isAlive()) ffmpeg.destroyForcibly(); } catch (Exception ignored) {}
            try { if (probe != null && probe.isAlive()) probe.destroyForcibly(); } catch (Exception ignored) {}
        }
    }

    static void delete(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); } catch (IOException ignored) { }
    }

    private StoryVideo() {}
}
