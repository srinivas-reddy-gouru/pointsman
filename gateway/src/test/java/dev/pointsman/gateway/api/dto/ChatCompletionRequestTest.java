package dev.pointsman.gateway.api.dto;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ChatCompletionRequest} — primarily the {@code isStreaming()}
 * convenience method which must safely handle a null {@code stream} field.
 */
class ChatCompletionRequestTest {

    private static final List<ChatMessage> MESSAGES =
            List.of(new ChatMessage("user", "Hello"));

    @Test
    void isStreamingReturnsFalseWhenStreamFieldIsNull() {
        var req = new ChatCompletionRequest("gpt-4o-mini", MESSAGES, null, null, null);

        assertThat(req.isStreaming()).isFalse();
    }

    @Test
    void isStreamingReturnsFalseWhenStreamIsFalse() {
        var req = new ChatCompletionRequest("gpt-4o-mini", MESSAGES, null, null, false);

        assertThat(req.isStreaming()).isFalse();
    }

    @Test
    void isStreamingReturnsTrueWhenStreamIsTrue() {
        var req = new ChatCompletionRequest("gpt-4o-mini", MESSAGES, null, null, true);

        assertThat(req.isStreaming()).isTrue();
    }

    @Test
    void allFieldsAreAccessible() {
        var req = new ChatCompletionRequest("gpt-4o-mini", MESSAGES, 512, 0.7, false);

        assertThat(req.model()).isEqualTo("gpt-4o-mini");
        assertThat(req.messages()).hasSize(1);
        assertThat(req.maxTokens()).isEqualTo(512);
        assertThat(req.temperature()).isEqualTo(0.7);
        assertThat(req.stream()).isFalse();
    }

    @Test
    void nullOptionalFieldsAreAllowed() {
        var req = new ChatCompletionRequest("gpt-4o-mini", MESSAGES, null, null, null);

        assertThat(req.maxTokens()).isNull();
        assertThat(req.temperature()).isNull();
        assertThat(req.stream()).isNull();
    }
}
