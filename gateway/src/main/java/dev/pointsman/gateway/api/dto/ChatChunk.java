package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * A single streaming chunk emitted during a {@code "stream": true} response.
 *
 * <p>All three upstream providers (OpenAI, Anthropic, Ollama) are normalised
 * into this common shape by their respective provider adapters. Clients always
 * receive a consistent SSE stream regardless of which provider handled the request.
 *
 * <ul>
 *   <li>{@code object} is always {@code "chat.completion.chunk"}</li>
 *   <li>Each chunk is serialised to JSON and sent as an individual SSE {@code data:} line</li>
 *   <li>The final SSE line is {@code data: [DONE]} (not an instance of this class)</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatChunk(
    String id,
    String object,
    long created,
    String model,
    List<ChatChoiceDelta> choices,
    Usage usage
) {

    /**
     * Usage-less chunk (every delta except a provider's final usage-bearing chunk). {@code usage}
     * is attached only when the provider reports token counts on the stream (OpenAI's
     * {@code stream_options}-style final chunk) — before it existed, EVERY streamed response
     * ledgered 0 tokens / $0 (caught by {@code ExactlyOnceAccountingTest}). NON_NULL keeps the
     * client wire shape unchanged: the field appears only when present, exactly like OpenAI's.
     */
    public ChatChunk(String id, String object, long created, String model,
                     List<ChatChoiceDelta> choices) {
        this(id, object, created, model, choices, null);
    }
}
