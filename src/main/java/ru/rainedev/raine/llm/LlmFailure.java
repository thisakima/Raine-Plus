package ru.rainedev.raine.llm;

/** Status-bearing endpoint error; response bodies never need to be parsed by callers. */
public final class LlmFailure extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final int status;
    public LlmFailure(int status, String message) { super(message); this.status = status; }
    public int status() { return status; }
    /** Запрос не влез в контекст модели: повтором не лечится, только сбросом разговора. */
    public boolean contextOverflow() {
        // 408/429 — лимит частоты, а не размер контекста: фраза «too many
        // tokens» в теле rate-limit'а иначе сбрасывала бы разговор
        if (status == 408 || status == 429 || requiresOperator()) {
            return false;
        }
        String text = getMessage() == null ? "" : getMessage().toLowerCase(java.util.Locale.ROOT);
        // "request too large" сюда не входит: так шлюзы отвечают и на слишком
        // большое ТЕЛО (скриншоты/вложения), и сброс контекста в дневник терял
        // бы разговор из-за размера картинок, а не переполнения модели.
        return text.contains("context length") || text.contains("context_length")
                || text.contains("too many tokens") || text.contains("maximum context")
                || text.contains("prompt is too long");
    }
    public boolean retryable() {
        String text = getMessage() == null ? "" : getMessage().toLowerCase(java.util.Locale.ROOT);
        // Слишком длинный запрос повтором не лечится — только сокращением.
        if (contextOverflow() || requiresOperator()) {
            return false;
        }
        // Тело больше потолка BoundedRead — тоже не лечится повтором: шлюз
        // вернёт то же самое. Без этого 502 здесь считался retryable по статусу.
        if (text.contains("слишком большое тело") || text.contains("больше лимита")) {
            return false;
        }
        if (status == 408 || status == 429 || status >= 500) {
            return true;
        }
        // Шлюзы иногда сообщают о временно недоступной модели кодом 400 —
        // это не ошибка запроса, а перегрузка на их стороне. Повтор помогает.
        if (status == 400) {
            return text.contains("модель недоступна")
                    || text.contains("model is unavailable")
                    || text.contains("model unavailable")
                    || text.contains("overloaded")
                    || text.contains("try again later");
        }
        return false;
    }
    public boolean requiresOperator() {
        if (status == 401 || status == 402) {
            return true;   // ключ невалиден или кончился баланс — без человека не лечится
        }
        if (status == 429) {
            // OpenAI-совместимые шлюзы отдают кончившуюся квоту как 429
            // insufficient_quota: это отказ ключа, а не временный rate limit
            String text = getMessage() == null ? "" : getMessage().toLowerCase(java.util.Locale.ROOT);
            return text.contains("insufficient_quota") || text.contains("quota exceeded");
        }
        if (status == 403) {
            // 403 бывает и модерационным отказом на конкретный запрос, и
            // географическим ограничением: глушить весь аккаунт на 5 минут
            // из-за одного отказа по контенту нельзя. Блокируем только явный
            // биллинг/quota
            String text = getMessage() == null ? "" : getMessage().toLowerCase(java.util.Locale.ROOT);
            // Русскоязычные шлюзы отвечают «недостаточно средств на балансе»:
            // без этих маркеров 403 не считался биллинговым, и при нескольких
            // ключах разговор падал, хотя следующий ключ был жив.
            return text.contains("quota") || text.contains("billing")
                    || text.contains("balance") || text.contains("payment")
                    || text.contains("credit") || text.contains("баланс")
                    || text.contains("оплат") || text.contains("средств")
                    || text.contains("квот") || text.contains("кредит");
        }
        return false;
    }
}
