package ru.rainedev.raine.telegram;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StoryImageTest {

    @org.junit.jupiter.api.BeforeAll
    static void ffmpegIsAvailable() throws Exception {
        // тесты гоняют настоящий ffmpeg и ffprobe: без них — пропуск, а не падение
        boolean present;
        try {
            Process probe = new ProcessBuilder("ffmpeg", "-version").start();
            present = probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0;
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
    void squarePhotoIsPaddedNotStretched(@TempDir Path dir) throws Exception {
        var source = makeImage(dir, "square.png", "640x640");
        var prepared = StoryImage.prepare(source);
        try {
            assertTrue(prepared.temporary(), "квадратное фото должно быть подготовлено");
            assertEquals("720,1280", dimensions(prepared.path()));
            assertTrue(topLeftIsBlack(prepared.path()), "верх холста должен быть чёрной заливкой");
        } finally {
            if (prepared.temporary()) StoryImage.delete(prepared.path());
        }
    }

    @Test
    void landscapePhotoIsPaddedNotCroppedToPortrait(@TempDir Path dir) throws Exception {
        var source = makeImage(dir, "landscape.png", "1280x720");
        var prepared = StoryImage.prepare(source);
        try {
            assertEquals("720,1280", dimensions(prepared.path()));
            assertTrue(topLeftIsBlack(prepared.path()), "верх холста должен быть чёрной заливкой");
            assertTrue(leftEdgeIsNotBlack(prepared.path()),
                    "по центру по горизонтали должно быть само фото, а не заливка");
        } finally {
            if (prepared.temporary()) StoryImage.delete(prepared.path());
        }
    }

    @Test
    void alreadyVerticalPhotoIsNotReencoded(@TempDir Path dir) throws Exception {
        var source = makeImage(dir, "vertical.png", "720x1280");
        var prepared = StoryImage.prepare(source);
        try {
            assertFalse(prepared.temporary(), "фото нужных пропорций не перекодируется");
            assertEquals(source, prepared.path());
        } finally {
            if (prepared.temporary()) StoryImage.delete(prepared.path());
        }
    }

    private static Path makeImage(Path dir, String name, String size) throws Exception {
        Path file = dir.resolve(name);
        Process make = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi",
                "-i", "color=red:s=" + size + ":d=1", "-frames:v", "1", file.toString())
                .inheritIO().start();
        assertTrue(make.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, make.exitValue());
        return file;
    }

    private static String dimensions(Path file) throws Exception {
        Process probe = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=width,height", "-of", "csv=p=0", file.toString()).start();
        String value = new String(probe.getInputStream().readAllBytes()).strip();
        assertTrue(probe.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, probe.exitValue());
        return value;
    }

    /** Пиксель в левом верхнем углу должен быть чёрным. */
    private static boolean topLeftIsBlack(Path file) throws Exception {
        byte[] rgb = pixel(file, "crop=1:1:0:0");
        return rgb.length >= 3 && (rgb[0] & 255) < 10 && (rgb[1] & 255) < 10 && (rgb[2] & 255) < 10;
    }

    /** Пиксель на левом краю по центру высоты — там уже само фото. */
    private static boolean leftEdgeIsNotBlack(Path file) throws Exception {
        byte[] rgb = pixel(file, "crop=1:1:2:640");
        return rgb.length >= 3 && ((rgb[0] & 255) > 100 || (rgb[1] & 255) > 100 || (rgb[2] & 255) > 100);
    }

    private static byte[] pixel(Path file, String crop) throws Exception {
        Process pixel = new ProcessBuilder("ffmpeg", "-v", "error", "-i", file.toString(),
                "-vf", "format=rgb24," + crop, "-frames:v", "1", "-f", "rawvideo", "-").start();
        byte[] rgb = pixel.getInputStream().readAllBytes();
        assertTrue(pixel.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, pixel.exitValue());
        return rgb;
    }
}
