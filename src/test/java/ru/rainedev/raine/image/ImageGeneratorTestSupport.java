package ru.rainedev.raine.image;

/**
 * Доступ к приватным строковым константам {@link ImageGenerator} для тестов.
 * <p>
 * Константы — часть запроса к рисующей модели, и их содержание важно
 * проверять: именно там жили формулировки, из-за которых обувь выходила
 * бесформенным пятном. Рефлексия здесь дешевле, чем расширять публичный
 * интерфейс генератора ради тестов.
 */
final class ImageGeneratorTestSupport {

    private ImageGeneratorTestSupport() {}

    static String negativeNatural() {
        return constant("BASE_NEGATIVE_NATURAL");
    }

    static String detailTail() {
        return constant("DETAIL_TAIL");
    }

    static String qualityGate() {
        return constant("QUALITY_GATE");
    }

    private static String constant(String name) {
        try {
            var field = ImageGenerator.class.getDeclaredField(name);
            field.setAccessible(true);
            return String.valueOf(field.get(null));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Нет константы " + name + " в ImageGenerator", e);
        }
    }
}
