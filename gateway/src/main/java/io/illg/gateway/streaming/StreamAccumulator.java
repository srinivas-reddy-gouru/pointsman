package io.illg.gateway.streaming;

import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatChoiceDelta;
import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;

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

    /** Fold one streamed chunk into the running answer. */
    public void add(ChatChunk chunk) {
        if (id == null) {
            id = chunk.id();
            model = chunk.model();
            created = chunk.created();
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
     * The assembled non-streaming response for the cache. {@code usage} is {@code null} — streamed
     * chunks carry no token counts (like Ollama), so the savings metric counts the request, not tokens.
     */
    public ChatCompletionResponse toResponse() {
        return new ChatCompletionResponse(
                id, "chat.completion", created, model,
                List.of(new ChatChoice(0, new ChatMessage(role, content.toString()), finishReason)),
                null);
    }
}
