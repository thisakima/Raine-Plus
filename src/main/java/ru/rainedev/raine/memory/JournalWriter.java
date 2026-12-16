package ru.rainedev.raine.memory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;

/**
 * Превращает сегодняшний разговор и воспоминания в страницу личного дневника.
 * <p>
 * В отличие от {@link DiaryWriter}, здесь нет структуры и векторов: это
 * письмо от первого лица, со всеми «блин», «капец», «я так устала» и
 * прочими признаками живого человека, который пишет себе в тетрадку.
 * <p>
 * Одна страница — один день. Дописывается, если в течение дня случается
 * что-то ещё.
 */
public final class JournalWriter {

    private static final Logger log = LoggerFactory.getLogger(JournalWriter.class);

    private static final int MAX_ATTEMPTS = 2;

    private final Journal journal;
    private final Diary diary;
    private final LlmClient llm;
    private final java.util.function.Supplier<String> reflectPrompt;

    public JournalWriter(Journal journal, Diary diary, LlmClient llm,
                         java.util.function.Supplier<String> reflectPrompt) {
        this.journal = journal;
        this.diary = diary;
        this.llm = llm;
        this.reflectPrompt = reflectPrompt;
    }

    /**
     * Пишет (или дописывает) страницу за сегодня. Если сегодня уже писалось,
     * модель получает прежний текст и просится дописать новое, а не
     * переписать всё заново.
     */
    public void reflect(String systemPrompt, List<Message> recentContext) {
        reflectResult(systemPrompt, recentContext);
    }

    /**
     * То же, но честно сообщает, записалась ли страница: инструмент не должен
     * отвечать «Diary page written», когда на диске ничего нет.
     * @return true, если страница действительно дописана
     */
    public boolean reflectResult(String systemPrompt, List<Message> recentContext) {
        LocalDate today = LocalDate.now();
        String existing = journal.read(today).map(Journal.Page::text).orElse("");
        String recentPages = recentPages();
        String todayFacts = todayFacts();

        StringBuilder brief = new StringBuilder();
        brief.append("<recent_conversations>\n");
        for (Message m : recentContext) {
            String role = m.role() == null ? "" : m.role().name().toLowerCase(java.util.Locale.ROOT);
            String content = m.content() == null ? "" : m.content();
            if (content.length() > 600) {
                int cut = 600;
                // не рвём эмодзи пополам: непарный суррогат портит промпт
                if (Character.isHighSurrogate(content.charAt(cut - 1))) {
                    cut--;
                }
                content = content.substring(0, cut) + "…";
            }
            brief.append(role).append(": ").append(content).append('\n');
        }
        brief.append("</recent_conversations>\n");

        if (!todayFacts.isBlank()) {
            brief.append("\n<today_in_diary>\n").append(todayFacts).append("\n</today_in_diary>\n");
        }
        // чем давно не пользовалась — материал для рефлексии: «а я давно
        // никому не звонила». Без этого размышления видят только настроение,
        // но не привычки. Формулировка — только факт, без указаний
        String staleTools = ru.rainedev.raine.core.ToolUsage.staleBlock(
                ru.rainedev.raine.core.ToolUsage.knownNames());
        if (!staleTools.isBlank()) {
            brief.append("\n<rarely_used_things>\n").append(staleTools)
                    .append("\nJust so these exist in view while you reflect. Whether any of it ")
                    .append("means anything to you right now — that's entirely yours to decide, ")
                    .append("including deciding it means nothing.\n")
                    .append("</rarely_used_things>\n");
        }
        if (!existing.isBlank()) {
            brief.append("\n<what_i_already_wrote_today>\n")
                    .append(existing)
                    .append("\n</what_i_already_wrote_today>\n")
                    .append("\nDon't repeat what's already written. Add a new section about what ")
                    .append("happened since then — new thoughts, new events, how my mood changed.\n");
        }
        if (!recentPages.isBlank()) {
            brief.append("\n<recent_diary_pages>\n").append(recentPages)
                    .append("\n</recent_diary_pages>\n");
        }

        List<Message> conversation = new ArrayList<>();
        conversation.add(Message.user(brief.toString()));
        conversation.add(Message.user(reflectPrompt.get()));

        String text = "";
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            ChatResponse response = llm.chat(systemPrompt, conversation, null);
            if (ModelText.invalidMemoryReply(response)) return false;
            if (response.truncated()) {
                // Обрезанная страница — половина мысли; не сохраняем её как день.
                log.warn("Страница дневника обрезана по длине, попытка {}", attempt);
                conversation.add(Message.user("The page was cut off. Write a shorter one."));
                continue;
            }
            String content = response.text() == null ? "" : response.text().strip();
            if (content.isBlank()) {
                conversation.add(Message.user("Tools are not available. Write the diary page as plain text."));
                continue;
            }
            if (ru.rainedev.raine.memory.ModelText.looksLikeToolCall(content)) {
                conversation.add(Message.user("No tools. Write the diary page as plain text only."));
                continue;
            }
            text = content;
            break;
        }
        if (text.isBlank()) {
            log.warn("Рефлексия дня не получилась — страница не дописана");
            return false;
        }
        // дата захвачена в начале: LLM-вызов мог переходить полночь, и
        // appendToday записал бы вчерашние мысли на сегодняшнюю страницу
        journal.append(today, text);
        return true;
    }

    /**
     * Свежие страницы дневника, кроме сегодняшней — чтобы она не повторяла
     * вчерашнее слово в слово.
     */
    private String recentPages() {
        StringBuilder out = new StringBuilder();
        LocalDate today = LocalDate.now();
        for (Journal.Page page : journal.recent(Integer.MAX_VALUE)) {
            if (page.date().equals(today)) {
                continue;
            }
            // все прежние страницы целиком: рефлексия должна видеть, что она
            // уже писала, а не угадывать по трём обрывкам
            out.append("## ").append(page.date()).append("\n")
                    .append(page.text().strip()).append("\n\n");
        }
        return out.toString();
    }

    /**
     * Факты за сегодня из обычного дневника — материал для рефлексии.
     * Без этого она писала бы из воздуха, а так опирается на реальные
     * разговоры и события.
     */
    private String todayFacts() {
        StringBuilder out = new StringBuilder();
        // по свежести (id — время создания): query с пустым вектором сортирует
        // по уверенности, и самые свежие факты дня обрезались первыми
        List<DiaryEntry> fresh = diary.query(new double[0]).stream()
                .map(Diary.Match::entry)
                .filter(entry -> isToday(entry.id()))
                .sorted((a, b) -> DiaryEntry.compareIds(b.id(), a.id()))
                .toList();
        for (DiaryEntry entry : fresh) {
            out.append("- ").append(entry.body().strip().replace("\n", " ")).append('\n');
        }
        return out.toString();
    }

    private static boolean isToday(String id) {
        try {
            long epoch = Long.parseLong(id);
            LocalDate day = java.time.Instant.ofEpochSecond(epoch)
                    .atZone(java.time.ZoneId.systemDefault()).toLocalDate();
            return day.equals(LocalDate.now());
        } catch (NumberFormatException | java.time.DateTimeException e) {
            return false;
        }
    }
}
