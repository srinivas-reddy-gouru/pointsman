package dev.pointsman.gateway.streaming;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;

import java.util.List;

/**
 * Accumulates streaming {@link ChatChunk} deltas (the write path of streaming-response caching) into a
 * single assembled {@link ChatCompletionResponse}, so the answer can be cached once and later replayed
 * in either transport. Fed each chunk as it is forwarded to the client; the result is stored only when
 * the stream completes successfully (never a partial / errored / cancelled stream).
 */
public class StreamAccumulator {

    private final StringBuilder content = new StringBuilder();
    private String id;
    private String model;
    private long created;
    private String role = "assistant";
    private String finishReason;
    private dev.pointsman.gateway.api.dto.Usage usage;

    /** Fold one streamed chunk into the running answer. */
    public void add(ChatChunk chunk) {
        if (id == null) {
            id = chunk.id();
            model = chunk.model();
            created = chunk.created();
        }
        if (chunk.usage() != null) {
            usage = chunk.usage();   // the provider's usage-bearing (final) chunk — keep the last
        }
        if (chunk.choices() == null) {
            return;
        }
        for (ChatChoiceDelta d : chunk.choices()) {
            if (d.delta() != null) {
                if (d.delta().role() != null) {
                    role = d.delta().role();
                }
                if (d.delta().content() != null) {
                    content.append(d.delta().content());
                }
            }
            if (d.finishReason() != null) {
                finishReason = d.finishReason();
            }
        }
    }

    /** Whether anything worth caching was accumulated (mirrors "only cache non-empty completions"). */
    public boolean hasContent() {
        return content.length() > 0;
    }

    /**
     * B-3: a local completion-token tally for the budget reconcile when the provider reported NO stream
     * usage (an abort before a usage-bearing chunk, or an adapter that doesn't map stream usage). The same
     * 4-chars/token heuristic {@code TokenEstimator}/{@code RequestProfile} use, so a truncated stream still
     * charges its partial output — never free. Only consulted when {@code usage == null}.
     */
    public long estimatedCompletionTokens() {
        return content.length() / 4L;
    }

    /**
     * The assembled non-streaming response for the cache AND the ledger. {@code usage} is the
     * provider's stream-reported counts when a usage-bearing chunk arrived (the OpenAI-shape
     * adapters map it — before that, every streamed response ledgered 0 tokens/$0, caught by
     * {@code ExactlyOnceAccountingTest}); {@code null} when the provider reported none (the
     * Anthropic/Ollama adapters don't map stream usage yet — flagged, not faked).
     */
    public ChatCompletionResponse toResponse() {
        return new ChatCompletionResponse(
                id, "chat.completion", created, model,
                List.of(new ChatChoice(0, new ChatMessage(role, content.toString()), finishReason)),
                usage);
    }
}
