package ru.rainedev.raine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * Итог звонка становится событием её дня: с кем, сколько, о чём.
 * Текст — факт, а не приказ; проверяем, что расшифровка и участники на месте.
 */
class CallTranscriptTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void failedOutgoingCallIsNotAnIncomingCall() {
        String text = RaineApp.callFailureNotification("Аня", 42, true);
        assertTrue(text.contains("You called Аня"));
        assertFalse(text.contains("called you"));
        assertTrue(RaineApp.callFailureNotification("", 42, false).contains("user 42 called you"));
    }

    @Test
    void outgoingCallThatNeverConnectedIsStillAnEvent() {
        String text = RaineApp.outgoingCallEndedNotification("Аня", 42);
        assertTrue(text.contains("You called Аня"), text);
        assertTrue(text.contains("ended before it connected"), text);
        assertFalse(text.contains("called you"), text);
        assertTrue(RaineApp.outgoingCallEndedNotification("", 42).contains("user 42"));
    }

    @Test
    void wrongCallOrPeerCannotAffectAnotherCall() {
        var call = new it.tdlight.jni.TdApi.Call();
        call.id = 7;
        call.userId = 42;
        var event = mapper.createObjectNode().put("event", "send_signaling").put("call_id", 7);
        assertTrue(RaineApp.belongsToCall(event, call));
        event.put("event", "call_failed");
        assertFalse(RaineApp.belongsToCall(event, call));
        assertTrue(RaineApp.belongsToCall(event.put("user_id", 42), call));
        assertFalse(RaineApp.belongsToCall(event.put("user_id", 43), call));
        assertFalse(RaineApp.belongsToCall(event.put("user_id", 42).put("call_id", 7.5), call));
        assertFalse(RaineApp.belongsToCall(event.put("call_id", 4294967303L), call));
    }

    @Test
    void longGroupCallKeepsFinalPlansAndDoesNotInventSpeakers() {
        var turns = mapper.createArrayNode();
        for (int i = 0; i < 20; i++) {
            turns.addObject().put("who", "caller").put("text", "раньше " + "а".repeat(300));
        }
        turns.addObject().put("who", "caller").put("text", "встречаемся в пятницу");
        turns.addObject().put("who", "raine").put("text", "хорошо");
        turns.addObject().put("who", "other").put("text", "я тоже приду");
        String text = RaineApp.callTranscriptNotification("Чат", 119, turns, true);
        assertTrue(text.contains("group voice chat in Чат (about 2 min)"));
        assertTrue(text.contains("participant: встречаемся в пятницу\nyou: хорошо"));
        assertFalse(text.contains("you: я тоже приду"));
        assertFalse(text.contains("Чат: встречаемся"));
        assertTrue(text.length() < 3300);
    }

    @Test
    void missingTranscriptDoesNotMakeAnHourLongCallShort() {
        String text = RaineApp.callTranscriptNotification("Чат", 3600, null);
        assertFalse(text.contains("short"));
        assertTrue(text.contains("No speech was transcribed."));
    }

    @Test
    void transcriptNamesBothSidesAndMentionsDuration() throws Exception {
        var turns = mapper.readTree("""
                [{"who":"caller","text":"привет, ты чего трубку не берёшь?"},
                 {"who":"raine","text":"да взяла я, руки заняты были"}]
                """);
        String text = RaineApp.callTranscriptNotification("Акима", 180, turns);

        assertTrue(text.contains("phone call with Акима"), text);
        assertTrue(text.contains("3 min"), text);
        assertTrue(text.contains("Акима: привет"), text);
        assertTrue(text.contains("you: да взяла я"), text);
        assertTrue(text.contains("This is part of your day"), text);
    }

    @Test
    void emptyCallIsStillAnEvent() throws Exception {
        String text = RaineApp.callTranscriptNotification("Акима", 5, mapper.readTree("[]"));
        assertTrue(text.contains("short and nothing much"), text);
        assertFalse(text.contains("Here is what was said"), text);
    }

    @Test
    void veryLongCallIsTrimmed() throws Exception {
        String longLine = "очень длинная реплика ".repeat(400);
        var turns = mapper.readTree(mapper.createArrayNode()
                .add(mapper.createObjectNode().put("who", "caller").put("text", longLine))
                .toString());
        String text = RaineApp.callTranscriptNotification("Акима", 3600, turns);
        assertTrue(text.length() < 6000, "расшифровка не должна раздувать контекст: " + text.length());
        assertTrue(text.contains("…"), text);
    }
}
