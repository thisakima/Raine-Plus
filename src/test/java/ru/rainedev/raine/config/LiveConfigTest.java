package ru.rainedev.raine.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LiveConfigTest {

    private static final String MINIMAL = """
            api_id=1
            api_hash=hash
            phone=+70000000000
            llm_base_url=http://example
            llm_model=model
            llm_api_key=key
            """;

    private static Path configIn(Path dir, String extra) throws IOException {
        Path file = dir.resolve("config.properties");
        Files.writeString(file, MINIMAL + extra);
        return file;
    }

    @Test
    void editedSettingIsPickedUpWithoutRestart(@TempDir Path dir) throws IOException {
        // горячая правка осталась одна — температура; поведение конфигом не задаётся
        Path file = configIn(dir, "llm_temperature=0.2\n");
        List<Double> applied = new ArrayList<>();
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            live.onChange(fresh -> applied.add(fresh.llm().temperature()));
            assertEquals(List.of(0.2), applied, "настройки применяются сразу при подключении");

            Files.writeString(file, Files.readString(file).replace("llm_temperature=0.2",
                    "llm_temperature=1.1"));
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertTrue(live.checkOnce(), "правка должна заметиться");
            assertEquals(List.of(0.2, 1.1), applied);
            assertEquals(1.1, live.current().llm().temperature());
        }
    }

    @Test
    void legacyBehaviourKeysAreIgnoredNotResurrected(@TempDir Path dir) throws IOException {
        // старые ключи в живом файле не падают, не применяются и не дописываются обратно
        Path file = configIn(dir, "night_sleep=false\nmoment_max_steps=5\nchat_max_history_length=2000\n");
        Config config = Config.load(file);
        assertNotNull(config);
        String written = Files.readString(file);
        assertFalse(written.contains("night_bedtime_from"), "старые окна не возвращаются: " + written);
        assertTrue(written.contains("night_sleep=false"), "строка файла не переписывается");
    }

    @Test
    void untouchedFileChangesNothing(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            assertFalse(live.checkOnce(), "файл не трогали — перечитывать нечего");
        }
    }

    @Test
    void replacementWithSameSizeAndTimestampIsReloaded(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "llm_temperature=0.2\n");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            Path replacement = dir.resolve("replacement.properties");
            Files.writeString(replacement, Files.readString(file).replace("llm_temperature=0.2",
                    "llm_temperature=0.3"));
            Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(file));
            Files.move(replacement, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            assertTrue(live.checkOnce());
            assertEquals(0.3, live.current().llm().temperature());
        }
    }

    @Test
    void brokenFileLeavesPreviousSettingsInPlace(@TempDir Path dir) throws IOException {
        Path file = configIn(dir, "");
        try (LiveConfig live = new LiveConfig(file, Config.load(file))) {
            String before = live.current().llm().model();

            // остановиться из-за опечатки посреди разговора — худшее, что можно сделать
            Files.writeString(file, "api_id=1\n");
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(
                    System.currentTimeMillis() + 2000));

            assertFalse(live.checkOnce());
            assertEquals(before, live.current().llm().model());
        }
    }
}
