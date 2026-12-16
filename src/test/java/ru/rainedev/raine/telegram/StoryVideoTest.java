package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StoryVideoTest {

    @org.junit.jupiter.api.BeforeAll
    static void ffmpegIsAvailable() throws Exception {
        // тесты гоняют настоящий ffmpeg/ffprobe: без него — пропуск, а не
        // падение (наличие бинарника — свойство машины, а не кода)
        boolean present;
        try {
            Process probe = new ProcessBuilder("ffmpeg", "-version").start();
            present = probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0;
            // StoryVideo зовёт и ffprobe: ffmpeg без него — тоже пропуск,
            // иначе тест падает по причине окружения, а не кода
            if (present) {
                Process probe2 = new ProcessBuilder("ffprobe", "-version").start();
                present = probe2.waitFor(10, TimeUnit.SECONDS) && probe2.exitValue() == 0;
            }
        } catch (Exception e) {
            present = false;
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(present, "ffmpeg/ffprobe недоступны — тест пропущен");
    }

    @Test
    void anAudioOnlyContainerIsNotAVideoStory(@TempDir Path dir) throws Exception {
        Path source = dir.resolve("music.mp4");
        var make = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi",
                "-i", "sine=frequency=550:duration=1", "-c:a", "aac", source.toString()).inheritIO().start();
        assertTrue(make.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, make.exitValue());
        assertThrows(IllegalStateException.class, () -> StoryVideo.prepare(source));
    }

    @Test
    void landscapeVideoIsPaddedNotStretched(@TempDir Path dir) throws Exception {
        var source = dir.resolve("landscape.mp4");
        Process make = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi",
                "-i", "color=red:s=320x240:d=1", "-c:v", "libx264", "-pix_fmt", "yuv420p", source.toString())
                .inheritIO().start();
        assertTrue(make.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, make.exitValue());
        var prepared = StoryVideo.prepare(source);
        try {
            assertTrue(prepared.duration() > 0);
            Process probe = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=width,height,sample_aspect_ratio", "-of", "csv=p=0",
                    prepared.path().toString()).start();
            String dimensions = new String(probe.getInputStream().readAllBytes());
            assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, probe.exitValue());
            assertTrue(dimensions.contains("720,1280,1:1"), dimensions);
            Process pixel = new ProcessBuilder("ffmpeg", "-v", "error", "-i", prepared.path().toString(),
                    "-vf", "format=rgb24,crop=1:1:0:0", "-frames:v", "1", "-f", "rawvideo", "-").start();
            byte[] rgb = pixel.getInputStream().readAllBytes();
            assertTrue(pixel.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, pixel.exitValue());
            assertTrue(rgb.length >= 3 && (rgb[0] & 255) < 10, "top of canvas must be padding");
        } finally {
            StoryVideo.delete(prepared.path());
        }
    }
}
