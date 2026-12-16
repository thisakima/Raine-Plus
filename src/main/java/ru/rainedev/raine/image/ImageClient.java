package ru.rainedev.raine.image;

/**
 * Общий интерфейс генератора картинок. Под ним живут и очередь добровольцев
 * (StableHorde), и прямой платный эндпоинт (OpenAI-compatible) — выбирается
 * по конфигу при запуске.
 */
public interface ImageClient {

    boolean isAvailable();

    /** Выбор протокола зависит от хоста сервиса, а не от текста пути запроса. */
    static java.util.Optional<ImageClient> configured(ru.rainedev.raine.config.Config.Camera camera) {
        String url = camera.baseUrl();
        if (!camera.enabled() || url == null || url.isBlank()
                || camera.apiKey() == null || camera.apiKey().isBlank()
                || camera.models() == null || camera.models().isEmpty()) {
            return java.util.Optional.empty();
        }
        try {
            var uri = java.net.URI.create(url.strip());
            if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException("Expected an HTTP endpoint");
            }
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            if (host.equals("aihorde.net") || host.endsWith(".aihorde.net")) {
                return java.util.Optional.of(new HordeClient(url.strip(), camera.apiKey(), camera.models()));
            }
            String reference = camera.referenceImage();
            var path = reference == null || reference.isBlank() ? null : java.nio.file.Path.of(reference.strip());
            return java.util.Optional.of(new OpenAiImageClient(url.strip(), camera.apiKey(), camera.models(), path));
        } catch (IllegalArgumentException invalid) {
            org.slf4j.LoggerFactory.getLogger(ImageClient.class)
                    .warn("Камера отключена. Проверьте camera_base_url и camera_reference_image.");
            return java.util.Optional.empty();
        }
    }

    /**
     * Понимает ли модель ключевые слова с весами ((masterpiece:1.3)) или
     * ждёт обычный связный текст.
     * <p>
     * Разница существенная: чекпойнты Stable Diffusion понимают теги, а
     * grok-imagine, DALL-E и подобные шлюзы — естественное описание
     * кадра, и развёрнутый текст у них выходит заметно лучше.
     */
    default boolean wantsKeywordPrompt() {
        return false;
    }

    /**
     * @param positive положительное описание
     * @param negative что исключить ( Horde учитывает, OpenAI-шлюз может игнорировать)
     * @param width    желаемая ширина
     * @param height   желаемая высота
     * @param cfgScale сила следования промпту (для Horde; OpenAI-шлюз игнорирует)
     * @param steps    число шагов (для Horde; OpenAI-шлюз игнорирует)
     * @return байты готовой картинки
     */
    byte[] generate(String positive, String negative, int width, int height, double cfgScale, int steps);

    /** Providers with an identity reference may use it only when the character is in frame. */
    default byte[] generate(String positive, String negative, int width, int height, double cfgScale, int steps,
                            boolean selfInFrame) {
        return generate(positive, negative, width, height, cfgScale, steps);
    }

    /**
     * Получит ли модель вместе с промптом референс с её лицом. Если нет
     * (Horde рисует по одному тексту, референс не настроен), облик приходится
     * описывать словами — иначе на каждом снимке другая девушка.
     */
    default boolean usesReference(boolean selfInFrame) {
        return false;
    }
}
