package ru.rainedev.raine.phone;

import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Диагностика стиля для журнала. Не меняет текст и не влияет на отправку.
 */
public final class StyleWatchdog {

    private static final Logger log = LoggerFactory.getLogger("style-watchdog");

    private static final String LITERAL_MARKER = "\uFFFC";
    private static final String QUOTATION_MARKS = "«»‹›“”„‟‘’‚‛＂\"「」『』";
    // Точки внутри ссылок, кода и служебных обозначений не разделяют фразы.
    private static final String REFERENCE_PATTERN = "(?i:(?:https?://|www\\.)"
            + "[^\\s<>" + QUOTATION_MARKS + "]*[^\\s.?!…<>" + QUOTATION_MARKS + "])|:custom:[0-9]+:";
    private static final Pattern LITERAL = Pattern.compile(
            "(?s:```.*?```)|`[^`\\r\\n]+`|" + REFERENCE_PATTERN, Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern SENTENCE_PERIOD = Pattern.compile(
            "(?<!\\.)\\.\\s+(?=[\\p{L}\\p{N}(" + LITERAL_MARKER + "])", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern ABBREVIATION = Pattern.compile(
            "\\b(?:ул|пер|просп|пл|наб|ш|д|кв|г|гг|пос|стр|корп|им|обл|напр|см|рис|руб|мин|сек|т|др"
                    + "|т\\.\\s*[депк]|mr|mrs|ms|dr|st|etc|vs|e\\.g|i\\.e)$",
            Pattern.UNICODE_CHARACTER_CLASS | Pattern.CASE_INSENSITIVE);
    private static final Pattern INITIAL = Pattern.compile("\\b[\\p{Lu}&&[^ЯI]]$", Pattern.UNICODE_CHARACTER_CLASS);

    /** Точка между фразами в одном сообщении. */
    public boolean periodGlue(String text) {
        if (text != null && hasSentencePeriod(LITERAL.matcher(text).replaceAll(LITERAL_MARKER))) {
            log.info("PATTERN period-glue: {}", text.strip());
            return true;
        }
        return false;
    }

    private static boolean hasSentencePeriod(String prose) {
        var periods = SENTENCE_PERIOD.matcher(prose);
        while (periods.find()) {
            String before = prose.substring(0, periods.start());
            if (ABBREVIATION.matcher(before).find()) continue;
            if (Character.isUpperCase(prose.codePointAt(periods.end())) && INITIAL.matcher(before).find()) continue;
            return true;
        }
        return false;
    }

    /** Голые маскулинные самоформы: «понял», «согласен», «устал» как отдельное слово. */
    public boolean bareMasculine(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        // lookahead от начала фразы не видел местоимение: матч начинался с
        // пробела перед глаголом, где «он»/«ты» уже позади. Проверяем слово
        // ДО глагола отдельно — иначе «он понял» ложно считалось её самоформой
        var m = java.util.regex.Pattern
                .compile("(?<![\\p{L}])(понял|согласен|устал|пошёл|рад|выспался|лежал)(?![\\p{L}])")
                .matcher(lower);
        boolean found = false;
        while (m.find()) {
            // слово перед глаголом: если это местоимение, это чужое действие
            String before = lower.substring(0, m.start()).strip();
            String lastWord = before.isEmpty() ? ""
                    : before.substring(before.lastIndexOf(' ') + 1);
            if (lastWord.equals("он") || lastWord.equals("она") || lastWord.equals("они")
                    || lastWord.equals("ты") || lastWord.equals("вы")) {
                continue;
            }
            found = true;
            break;
        }
        if (found) log.info("PATTERN bare-masculine: {}", text.strip());
        return found;
    }

    /** Все проверки разом: логирует каждое совпадение. */
    public void check(String text) {
        periodGlue(text);
        bareMasculine(text);
        dryFacts(text);
    }

    /**
     * Эхо собеседника: её реплика дословно повторяет заметный кусок его
     * последней фразы («ты сам сказал» → «ты сам сказал, вот именно»,
     * «лимонка» → «лимонки нет»). Живой человек отвечает по существу или
     * молчит; зеркалить его слова обратно — самый читаемый ИИ-паттерн,
     * потому что видно прямо в переписке, а не по логу.
     * <p>
     * Порог как у проверки цитаты: короткие общие слова («да», «что»)
     * эхом не считаются. Сравнение без регистра и знаков.
     *
     * @return true, если её текст содержит кусок его фразы длиной от {@link #ECHO_MIN_CHARS}
     */
    public boolean echoes(String herText, String theirText) {
        if (herText == null || theirText == null) return false;
        String needle = comparable(herText);
        String hay = comparable(theirText);
        if (needle.length() < ECHO_MIN_CHARS || hay.length() < ECHO_MIN_CHARS) return false;
        // дословное вложение или длинный общий кусок («ты сам сказал» в обоих):
        // её ответка часто берёт начало его фразы, а не всю целиком
        // LCS — O(n·m): для подписи к сторис, которая сверяется со всеми
        // последними репликами, длинные тексты превращались в минуты CPU.
        // Первые 1200 знаков содержат искомую фразу в подавляющем большинстве.
        String shortNeedle = needle.length() > 1200 ? needle.substring(0, 1200) : needle;
        String shortHay = hay.length() > 1200 ? hay.substring(0, 1200) : hay;
        boolean found = needle.contains(hay) || hay.contains(needle)
                || longestCommonSubstring(shortNeedle, shortHay) >= ECHO_MIN_CHARS;
        if (found) {
            log.info("PATTERN echo: her={} | his={}", herText.strip(), theirText.strip());
        }
        return found;
    }

    /** Длина самого длинного общего подстрокового куска; фразы короткие — DP по памяти ок. */
    private static int longestCommonSubstring(String a, String b) {
        int best = 0;
        int[] prev = new int[b.length() + 1];
        int[] curr = new int[b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                curr[j] = a.charAt(i - 1) == b.charAt(j - 1) ? prev[j - 1] + 1 : 0;
                if (curr[j] > best) best = curr[j];
            }
            int[] swap = prev;
            prev = curr;
            curr = swap;
            java.util.Arrays.fill(curr, 0);
        }
        return best;
    }

    /** Короче — эхо не отличить от обычных коротких слов («да», «что»).
     *  12: общий кусок «ты сам сказал» — 13 знаков, это и есть форма эха
     *  с его короткой фразы; «да ты че» и прочие общие места короче. */
    private static final int ECHO_MIN_CHARS = 12;

    /** Та же нормализация, что у проверки цитаты: буквы/цифры, нижний регистр. */
    private static String comparable(String text) {
        if (text == null) return "";
        return text.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ")
                .strip()
                .replaceAll("\\s+", " ");
    }

    /** Ответ-справка: два факта через запятую без единого слова состояния. */
    public boolean dryFacts(String text) {
        if (text == null || text.length() < 12) return false;
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        // «же» подстрокой находилось в «уже», «тоже», «жесть» — и dry-facts
        // почти никогда не срабатывал. Слова состояния проверяем как слова
        boolean hasState = false;
        for (String marker : new String[] {"умираю", "скучно", "сплю", "блин", "жесть", "устала",
                "лень", "бесит", "кайф", "норм", "а то", "наверн", "наверное", "мб", "же"}) {
            var word = java.util.regex.Pattern.compile("(?<![\\p{L}])" + java.util.regex.Pattern.quote(marker)
                    + "(?![\\p{L}])").matcher(lower);
            if (word.find()) {
                hasState = true;
                break;
            }
        }
        if (!hasState && text.length() - text.replace(",", "").length() >= 2) {
            log.info("PATTERN dry-facts: {}", text.strip());
            return true;
        }
        return false;
    }
}
