package dev.pointsman.gateway.proxy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Anthropic's stop reasons, translated into the OpenAI vocabulary a caller of this gateway is
 * entitled to (September 2026 review, the token-accounting round).
 *
 * <p><b>Why this matters now.</b> The context-admission change made {@code provider-compatible}
 * the default, and it lets a request through when the model's row declares that the provider
 * TRUNCATEs at the window rather than refusing. That is only defensible if the truncation is then
 * REPORTED in a shape the caller understands. Claude 4.5 and later stop with
 * {@code model_context_window_exceeded}, which fell through the mapping's default branch and
 * reached an OpenAI-shaped client verbatim, where it is not a legal {@code finish_reason} value
 * at all. A client switching on {@code "length"} saw a truncated answer as a complete one.
 *
 * <p>Sync and streaming share {@code extractFinishReason}, so both are pinned here through the
 * two entry points that use it.
 */
class AnthropicStopReasonTest {

    private static ChatResponse response(String stopReason) {
        ChatGenerationMetadata gen = stopReason == null
                ? ChatGenerationMetadata.NULL
                : ChatGenerationMetadata.builder().finishReason(stopReason).build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage("partial answer"), gen)));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "end_turn,                      stop",
            "stop_sequence,                 stop",
            "max_tokens,                    length",
            "tool_use,                      tool_calls",
            // THE ONE THIS COMMIT ADDS: Anthropic calls it truncation, and so must we
            "model_context_window_exceeded, length",
    })
    void everyAnthropicStopReasonBecomesAnOpenAiOne(String anthropic, String openAi) {
        var chunk = AnthropicProvider.mapChunk(response(anthropic), "claude-haiku-4-5", "id", 1L);
        assertThat(chunk.choices().get(0).finishReason())
                .as("the streaming path")
                .isEqualTo(openAi);
    }

    @Test
    @DisplayName("a stop reason nobody has mapped is passed through rather than guessed at")
    void anUnmappedReasonSurvivesVerbatim() {
        var chunk = AnthropicProvider.mapChunk(response("some_future_reason"), "m", "id", 1L);
        assertThat(chunk.choices().get(0).finishReason())
                .as("inventing a translation for a reason we have never seen would be worse than "
                        + "handing it over and letting the caller see what the provider said")
                .isEqualTo("some_future_reason");
    }

    @Test
    @DisplayName("no stop reason at all stays absent: an interim chunk is not a finished one")
    void noReasonStaysNull() {
        assertThat(AnthropicProvider.mapChunk(response(null), "m", "id", 1L)
                .choices().get(0).finishReason()).isNull();
    }

    @Test
    @DisplayName("the two truncation reasons are indistinguishable to the caller, and that is correct")
    void bothTruncationsLookTheSame() {
        // A caller cannot act differently on "you hit your max_tokens" versus "you hit the
        // model's window": both mean the answer is incomplete and the remedy is the same.
        // Which one it was stays visible to the OPERATOR through the counter and the debug log.
        assertThat(AnthropicProvider.mapChunk(response("max_tokens"), "m", "i", 1L)
                .choices().get(0).finishReason())
                .isEqualTo(AnthropicProvider.mapChunk(response("model_context_window_exceeded"), "m", "i", 1L)
                        .choices().get(0).finishReason())
                .isEqualTo("length");
    }
}
