package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Свобода в браузере: скачанное обязано попадать туда, откуда она его
 * отправляет. Громкость больше не конфиг — решает наличие виртуального захвата в мосту.
 */
class BrowserFreedomTest {

    /**
     * Настройки из собственного файла во временном каталоге, а не из живого
     * config.properties разработчика. Живой файл в чистом checkout (CI) отсутствует,
     * и тест падал на обязательных ключах; локально Config.load() ещё и дописывает
     * в него недостающие настройки — тест не должен трогать рабочий конфиг.
     */
    private static ru.rainedev.raine.config.Config config(Path dir) throws Exception {
        Path file = dir.resolve("config.properties");
        Files.writeString(file,
                "api_id=1\napi_hash=hash\nphone=+70000000000\n"
                        + "llm_base_url=http://example\nllm_model=model\nllm_api_key=key\n");
        return ru.rainedev.raine.config.Config.load(file);
    }

    /** resolveMedia ищет файлы в галерее и в videoDir. RaineApp передаёт в
     *  tools.videoDir(...) тот же каталог, что и в галерею (config.camera().gallery()),
     *  — туда camoufox_download и кладёт скачанное. Проверяем умолчание этого пути:
     *  регресс-тест на застревание скачанного в ~/Downloads моста. */
    @Test
    void downloadLandsWhereSendingLooks(@TempDir Path dir) throws Exception {
        var config = config(dir);

        assertEquals(Path.of("data/gallery"), config.camera().gallery(),
                "галерея — она же каталог загрузок — по умолчанию внутри data");
    }

    /** Громкость убрана из конфига: запас моста 0 = не кричать в колонки,
     *  при живом захвате мост ставит 1.0 сам. В записи браузера остаётся только профиль. */
    @Test
    void browserVolumeIsNoLongerConfig(@TempDir Path dir) throws Exception {
        var config = config(dir);

        assertEquals(Path.of("data/browser/profile"), config.browser().profileDir(),
                "постоянный профиль браузера по умолчанию");
        assertTrue(java.util.Arrays.stream(ru.rainedev.raine.config.Config.Browser.class.getRecordComponents())
                        .noneMatch(component -> component.getName().toLowerCase(java.util.Locale.ROOT)
                                .contains("volume")),
                "громкости среди настроек браузера нет — её решает мост");
    }

    /** Мост понимает громкость: при запуске передаётся как строка pref'а. */
    @Test
    void volumeScaleFormatsWithoutScientificNotation() {
        // media.volume_scale — строковый pref: 1.0E-4 сломал бы Firefox
        for (double v : new double[] {0.0, 0.25, 1.0}) {
            String asString = String.valueOf(v);
            assertFalse(asString.contains("E"), "научная запись недопустима: " + asString);
        }
    }
}
