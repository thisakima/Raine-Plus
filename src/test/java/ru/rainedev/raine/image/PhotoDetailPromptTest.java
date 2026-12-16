package ru.rainedev.raine.image;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Промпты рисования должны требовать детализации, а не только «реализма».
 * <p>
 * Две беды виделись в готовых снимках: обувь превращалась в тёмное пятно, а
 * лицо выходило похожей, но другой девушкой. Причина не в модели, а в
 * формулировках: «photorealistic» само по себе не заставляет рисовать шнурки
 * и подошву, а «same girl» без перечисления черт не держит сходство.
 * <p>
 * Проверки идут по файлам промптов и по строковым константам генератора —
 * именно они уходят в запрос.
 */
class PhotoDetailPromptTest {

    private static String read(String path) throws Exception {
        return Files.readString(Path.of("prompts-example", path));
    }

    @Test
    void styleDemandsResolvedDetail() throws Exception {
        String style = read("photo_style.md");
        assertTrue(style.contains("What the camera resolves"),
                "нужен раздел о том, что камера реально разрешает");
        assertTrue(style.contains("Footwear, when visible"),
                "требования к обуви применяются только к видимой обуви");
        assertTrue(style.contains("laces"), "шнурки должны быть в требованиях");
        assertTrue(style.contains("tread") || style.contains("sole"),
                "подошва должна быть в требованиях");
        assertTrue(style.toLowerCase(java.util.Locale.ROOT).contains("knuckles"),
                "руки без суставов — тот же дефект");
    }

    @Test
    void styleForbidsUndefinedExtremities() throws Exception {
        String style = read("photo_style.md");
        assertTrue(style.contains("undefined dark blob") || style.contains("dark blob"),
                "запрет на обувь-пятно должен быть назван");
    }

    @Test
    void identityHasAnOrderedCheck() throws Exception {
        String identity = read("photo_identity.md");
        assertTrue(identity.contains("Identity check"),
                "нужна проверка сходства, а не только описание черт");
        for (String anchor : new String[] {"Eyes", "Nose", "Lips", "Jaw", "Hair", "Skin"}) {
            assertTrue(identity.contains(anchor), "в проверке не хватает пункта: " + anchor);
        }
        // без этого «похожая, но другая» проходит как вариант
        assertTrue(identity.contains("different person"),
                "другая девушка должна называться браком, а не вариантом");
    }

    @Test
    void identityKeepsTheRealHairLength() throws Exception {
        String identity = read("photo_identity.md");
        // на референсе волосы длинные; в описании — до плеч, и это расхождение
        // уже ловилось на снимках со спины
        assertTrue(identity.contains("collarbone-to-shoulder")
                        || identity.contains("collarbone to shoulder"),
                "длина волос должна быть зафиксирована явно");
        assertTrue(identity.contains("never past the shoulder blades"),
                "верхняя граница длины тоже нужна");
    }

    @Test
    void negativeNamesTheCollapseCases() {
        String negative = ImageGeneratorTestSupport.negativeNatural();
        for (String bad : new String[] {"mushy shoes", "melted footwear", "generic face"}) {
            assertTrue(negative.contains(bad), "негатив должен содержать: " + bad);
        }
    }

    @Test
    void tailRepeatsTheTwoWeakSpots() {
        // правила стиля стоят в начале и размываются длиной запроса;
        // хвост идёт последним и держит их в свежем внимании
        String tail = ImageGeneratorTestSupport.detailTail();
        assertFalse(tail.isBlank(), "хвост детализации не должен быть пустым");
        assertTrue(tail.contains("laces"), tail);
        assertTrue(tail.contains("same girl"), tail);
        assertTrue(tail.contains("if the light calls for it"), "зерно зависит от света сцены");
    }

    @Test
    void qualityGateRejectsCollapsedFootwear() {
        String gate = ImageGeneratorTestSupport.qualityGate();
        assertTrue(gate.contains("undefined mass"),
                "автопроверка должна отклонять схлопнувшиеся конечности");
        assertTrue(gate.contains("same person") || gate.contains("someone else"),
                "автопроверка должна ловить подмену лица");
    }
}
