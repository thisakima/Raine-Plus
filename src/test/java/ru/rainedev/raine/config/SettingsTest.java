package ru.rainedev.raine.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsTest {

    private static Path fileWith(Path dir, String contents) throws IOException {
        Path file = dir.resolve("config.properties");
        Files.writeString(file, contents);
        return file;
    }

    @Test
    void missingSettingsAreAppendedWithTheirExplanation(@TempDir Path dir) throws IOException {
        // иначе о новых настройках можно узнать только из исходников
        Path file = fileWith(dir, "known=уже задано\n");
        Settings settings = Settings.read(file);
        settings.get("known", "по умолчанию", "давно известная");
        settings.get("fresh", "новое", "появилась в этой версии");

        settings.sync();

        String written = Files.readString(file);
        assertTrue(written.contains("# появилась в этой версии"), written);
        assertTrue(written.contains("fresh=новое"), written);
        assertFalse(written.contains("known=по умолчанию"), "уже заданное не переписывается: " + written);
        assertEquals("уже задано", Settings.read(file).get("known", "по умолчанию", "давно известная"));
    }

    @Test
    void spacesAroundAValueAreNotPartOfIt(@TempDir Path dir) throws IOException {
        // Properties хранит строку как есть: пробел, случайно оставленный
        // после «llm_model=model », уезжал в запрос к модели целиком
        Settings settings = Settings.read(fileWith(dir, "phone=+70000000000  \nllm_model=model \n"));

        assertEquals("+70000000000", settings.get("phone", "", ""));
        assertEquals("model", settings.get("llm_model", "", "модель"));
    }

    @Test
    void settingsAreReadableAfterBeingAppended(@TempDir Path dir) throws IOException {
        Path file = fileWith(dir, "known=1\n");
        Settings settings = Settings.read(file);
        settings.get("fresh", "значение", "пояснение");
        settings.sync();

        assertEquals("значение", Settings.read(file).get("fresh", "другое", "пояснение"));
    }

    @Test
    void requiredSettingSaysWhereToGetIt(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir, ""));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> settings.require("api_hash", "ключ приложения с my.telegram.org"));

        assertTrue(failure.getMessage().contains("my.telegram.org"), failure.getMessage());
        assertTrue(failure.getMessage().contains("RAINE_API_HASH"), failure.getMessage());
    }

    @Test
    void numberInsteadOfWordIsRejectedAtStartup(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir, "delay=скоро\n"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> settings.integer("delay", 30, "задержка"));

        assertTrue(failure.getMessage().contains("delay"), failure.getMessage());
    }

    @Test
    void valuesAreReadInTheirOwnTypes(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir,
                "count=7\nshare=0.25\nflag=true\nwhen=23:30\nwhere=data/diary\n"));

        assertEquals(7, settings.integer("count", 0, ""));
        assertEquals(0.25, settings.fraction("share", 0, ""));
        assertTrue(settings.flag("flag", false, ""));
        assertEquals(java.time.LocalTime.of(23, 30), settings.time("when", "00:00", ""));
        assertEquals(Path.of("data/diary"), settings.path("where", "", ""));
    }

    @Test
    void firstKeyIsReadAfterUtf8Bom(@TempDir Path dir) throws IOException {
        Settings settings = Settings.read(fileWith(dir, "\uFEFFcount: 7\n"));
        assertEquals(7, settings.integer("count", 0, ""));
    }

    @Test
    void percentInsteadOfFractionIsRejectedAtStartup(@TempDir Path dir) throws IOException {
        // diary_min_relatedness=80 при максимуме 1: раньше проходило молча и
        // recall навсегда пустел — теперь честная ошибка старта
        Settings settings = Settings.read(fileWith(dir, "diary_min_relatedness=80\n"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> settings.fraction("diary_min_relatedness", 0.80, "", 0, 1));

        assertTrue(failure.getMessage().contains("diary_min_relatedness"), failure.getMessage());
        assertTrue(failure.getMessage().contains("80"), failure.getMessage());
    }

    @Test
    void zeroContextLimitIsRejectedAtStartup(@TempDir Path dir) throws IOException {
        // context_token_limit=0 — зомби-цикл без единого вызова модели
        Settings settings = Settings.read(fileWith(dir, "context_token_limit=0\n"));

        assertThrows(IllegalStateException.class,
                () -> settings.integer("context_token_limit", 40000, "", 1000, 2_000_000_000L));
    }

    @Test
    void nanAndInfinityAreRejectedAsFractions(@TempDir Path dir) throws IOException {
        for (String bad : new String[] {"NaN", "Infinity", "-Infinity"}) {
            Settings settings = Settings.read(fileWith(dir, "share=" + bad + "\n"));
            assertThrows(IllegalStateException.class,
                    () -> settings.fraction("share", 0, "", 0, 1),
                    "значение " + bad + " обязано отклоняться");
        }
    }

    private static final String REQUIRED =
            "api_id=1\napi_hash=hash\nphone=+70000000000\nllm_base_url=http://example\n"
                    + "llm_model=model\nllm_api_key=key\n";

    @Test
    void explicitlyBlankValueStaysBlankWhenAllowed(@TempDir Path dir) throws IOException {
        // «character_surname=» значит «без фамилии»: обычный get() подменил бы
        // пустоту дефолтом, и фамилия появилась бы обратно вопреки файлу
        Path file = fileWith(dir, REQUIRED + "character_surname=\ncharacter_birthday=\n");
        Config config = Config.load(file);

        assertEquals("", config.character().surname());
        assertEquals("", config.character().birthday());
        assertEquals(config.character().name(), config.character().fullName());
    }

    @Test
    void absentValueStillUsesDefaultWhenBlankAllowed(@TempDir Path dir) throws IOException {
        Path file = fileWith(dir, REQUIRED);

        Config config = Config.load(file);

        assertEquals("Shirakawa", config.character().surname());
    }

    @Test
    void temperatureOnlyChangeDoesNotRequireRestart(@TempDir Path dir) throws IOException {
        // температура применяется на живой клиент; модель/адрес/ключ — стартовые
        Path file = fileWith(dir,
                "api_id=1\napi_hash=hash\nphone=+70000000000\nllm_base_url=http://example\n"
                        + "llm_model=model\nllm_api_key=key\nllm_temperature=0.2\n");
        Config initial = Config.load(file);
        Files.writeString(file, Files.readString(file).replace("llm_temperature=0.2", "llm_temperature=1.1"));
        Config fresh = Config.load(file);

        assertTrue(LiveConfig.restartChanges(initial, fresh).isEmpty(),
                "смена только температуры обязана считаться горячей");
    }

    @Test
    void modelChangeStillRequiresRestart(@TempDir Path dir) throws IOException {
        Path file = fileWith(dir,
                "api_id=1\napi_hash=hash\nphone=+70000000000\nllm_base_url=http://example\n"
                        + "llm_model=old\nllm_api_key=key\nllm_temperature=0.2\n");
        Config initial = Config.load(file);
        Files.writeString(file, Files.readString(file)
                .replace("llm_model=old", "llm_model=new")
                .replace("llm_temperature=0.2", "llm_temperature=1.1"));
        Config fresh = Config.load(file);

        assertEquals(java.util.List.of("llm"), LiveConfig.restartChanges(initial, fresh));
    }

    @Test
    void nothingIsWrittenWhenEverythingIsInPlace(@TempDir Path dir) throws IOException {
        Path file = fileWith(dir, "known=1\n");
        Settings settings = Settings.read(file);
        settings.get("known", "1", "давно известная");

        settings.sync();

        assertEquals("known=1\n", Files.readString(file));
    }

    @Test
    void longSettingsDoNotRoundThroughDouble(@TempDir Path dir) throws IOException {
        var settings = Settings.read(fileWith(dir, """
                exact=9007199254740993.0
                maximum=9223372036854775807.0
                overflow=-9223372036854775809
                scientific=0.5e5
                """));
        assertEquals(9007199254740993L, settings.number("exact", 0L, ""));
        assertEquals(Long.MAX_VALUE, settings.number("maximum", 0L, ""));
        assertEquals(50000L, settings.number("scientific", 0L, ""));
        assertThrows(IllegalStateException.class, () -> settings.number("overflow", 0L, ""));
    }
}
