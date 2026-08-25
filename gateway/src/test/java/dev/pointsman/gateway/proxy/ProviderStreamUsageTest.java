package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.api.AnthropicApi;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * STREAM USAGE ON THE NATIVE ADAPTERS: the accumulator keeps the last usage-bearing chunk and the
 * ledger reads the assembled response, so a chunk mapper that never attaches usage ledgers every
 * streamed response at 0 tokens / $0 (the corpus finding: 294 of 600 streamed responses per
 * provider carried no usage; the Anthropic and Ollama mappers built the usage-less ChatChunk
 * unconditionally - flagged in StreamAccumulator's javadoc, unfixed until now).
 *
 * <p>The contract these pins hold: usage attaches on EXACTLY the finish-reason-bearing chunk
 * (both vendors report final counts and the stop signal on the same event), never on interim
 * deltas - the client wire shape stays OpenAI's, where usage rides one final chunk.
 */
class ProviderStreamUsageTest {

    private static ChatResponse chunk(String text, String finishReason,
                                      org.springframework.ai.chat.metadata.Usage usage) {
        ChatGenerationMetadata gen = finishReason == null
                ? ChatGenerationMetadata.NULL
                : ChatGenerationMetadata.builder().finishReason(finishReason).build();
        ChatResponseMetadata meta = usage == null
                ? ChatResponseMetadata.builder().build()
                : ChatResponseMetadata.builder().usage(usage).build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text), gen)), meta);
    }

    private static DefaultUsage anthropicUsage(int input, int output, Integer read, Integer creation) {
        return new DefaultUsage(input, output, input + output,
                new AnthropicApi.Usage(input, output, creation, read));
    }

    // -- Anthropic ------------------------------------------------------------

    @Test
    @DisplayName("Anthropic: the finish-reason chunk carries the mapped usage")
    void anthropicFinalChunkCarriesUsage() {
        ChatChunk mapped = AnthropicProvider.mapChunk(
                chunk("", "end_turn", anthropicUsage(200, 50, null, null)),
                "claude-sonnet-4-5", "c1", 1L);

        assertThat(mapped.usage())
                .as("the final chunk's usage is what the accumulator latches and the ledger "
                        + "reads - dropping it here is the 0-token/$0 streamed row")
                .isNotNull();
        assertThat(mapped.usage().promptTokens()).isEqualTo(200);
        assertThat(mapped.usage().completionTokens()).isEqualTo(50);
    }

    @Test
    @DisplayName("Anthropic: stream usage runs the same cache normalization as sync (one usageOf)")
    void anthropicStreamUsageNormalizesCacheBuckets() {
        ChatChunk mapped = AnthropicProvider.mapChunk(
                chunk("", "end_turn", anthropicUsage(200, 50, 800, null)),
                "claude-sonnet-4-5", "c1", 1L);

        assertThat(mapped.usage().promptTokens())
                .as("input + cache_read, the inclusive semantics the sync path ruled - a stream "
                        + "must not resurrect the pre-normalization number")
                .isEqualTo(1000);
        assertThat(mapped.usage().cacheReadTokens()).isEqualTo(800);
    }

    @Test
    @DisplayName("Anthropic: interim deltas stay usage-free even when metadata carries counts")
    void anthropicInterimChunksStayUsageFree() {
        ChatChunk mapped = AnthropicProvider.mapChunk(
                chunk("del", null, anthropicUsage(200, 1, null, null)),
                "claude-sonnet-4-5", "c1", 1L);

        assertThat(mapped.usage())
                .as("Anthropic's message_start reports input tokens early - attaching them to "
                        + "every delta would put usage on interim chunks, a wire shape OpenAI "
                        + "clients do not expect")
                .isNull();
    }

    // -- Ollama ---------------------------------------------------------------

    @Test
    @DisplayName("Ollama: the done chunk's eval counts reach the wire as usage")
    void ollamaFinalChunkCarriesUsage() {
        ChatChunk mapped = OllamaProvider.mapChunk(
                chunk("", "stop", new DefaultUsage(30, 12, 42)),
                "llama3.3", "c1", 1L);

        assertThat(mapped.usage()).isNotNull();
        assertThat(mapped.usage().promptTokens()).isEqualTo(30);
        assertThat(mapped.usage().completionTokens()).isEqualTo(12);
        assertThat(mapped.usage().totalTokens()).isEqualTo(42);
    }

    @Test
    @DisplayName("Ollama: interim deltas and empty-usage finals stay usage-free")
    void ollamaInterimAndEmptyStayUsageFree() {
        assertThat(OllamaProvider.mapChunk(
                chunk("del", null, new DefaultUsage(30, 12, 42)), "llama3.3", "c1", 1L).usage())
                .isNull();
        assertThat(OllamaProvider.mapChunk(
                chunk("", "stop", new DefaultUsage(0, 0, 0)), "llama3.3", "c1", 1L).usage())
                .as("a zero-total usage object (Spring AI's empty default) stays off the wire, "
                        + "matching the OpenAI mapper's guard")
                .isNull();
    }
}
