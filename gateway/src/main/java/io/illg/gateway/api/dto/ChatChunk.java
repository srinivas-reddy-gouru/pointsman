package io.illg.gateway.api.dto;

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
    List<ChatChoiceDelta> choices
) {
}
