package io.illg.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * OpenAI-compatible streaming chunk.
 * object is always "chat.completion.chunk".
 * Serialized to JSON and sent as individual SSE data lines.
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
