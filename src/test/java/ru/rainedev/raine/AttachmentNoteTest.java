package ru.rainedev.raine;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

import it.tdlight.jni.TdApi;
import org.junit.jupiter.api.Test;

/**
 * Уведомление говорит, что в сообщении есть вложение.
 * <p>
 * Без этой строки «кинули скрины и спросили, почему у нас дороже» приходило
 * как «пришло сообщение в группе»: она не знала, что там картинка, и
 * отвечала на тему вообще, не открывая присланное. Ровно тот ответ
 * «ну в москве всё дороже, как будто ты не тут живёшь».
 */
class AttachmentNoteTest {

    private static TdApi.Message with(TdApi.MessageContent content) {
        TdApi.Message message = new TdApi.Message();
        message.content = content;
        return message;
    }

    @Test
    void photoIsAnnounced() {
        String note = RaineApp.attachmentNote(with(new TdApi.MessagePhoto()));
        assertTrue(note.contains("photo"), note);
        assertTrue(note.contains("open the chat"), note);
    }

    @Test
    void attachmentPromptLeavesWhetherToReplyOpen() {
        String note = RaineApp.attachmentNote(with(new TdApi.MessagePhoto()));
        assertTrue(note.contains("If you pick up the exchange"), note);
        assertFalse(note.contains("the answer is"), note);
    }

    @Test
    void fileKeepsItsName() {
        var doc = new TdApi.MessageDocument();
        doc.document = new TdApi.Document();
        doc.document.fileName = "prices.png";
        String note = RaineApp.attachmentNote(with(doc));
        assertTrue(note.contains("prices.png"), note);
    }

    @Test
    void plainTextHasNoNote() {
        var text = new TdApi.MessageText();
        text.text = new TdApi.FormattedText("просто сообщение", null);
        assertTrue(RaineApp.attachmentNote(with(text)).isEmpty(),
                "у обычного текста вложения нет — лишняя строка только путает");
    }

    @Test
    void nullContentIsSafe() {
        assertTrue(RaineApp.attachmentNote(with(null)).isEmpty());
    }
}
