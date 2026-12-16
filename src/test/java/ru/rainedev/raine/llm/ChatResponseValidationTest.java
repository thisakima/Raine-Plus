package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChatResponseValidationTest {
    @Test void filteredAndTokenLimitedRepliesAreIncomplete() {
        for (String reason : List.of("length", "max_tokens", "content_filter", "MAX_TOKENS")) {
            var response = new ChatResponse("id", "model",
                    List.of(new ChatResponse.Choice(0, Message.assistant("partial"), reason)), null);
            assertTrue(response.truncated(), reason);
        }
    }
}
