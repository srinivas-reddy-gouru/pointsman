package io.illg.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Token usage information returned in non-streaming responses.
 * Mirrors OpenAI's usage object so drop-in clients see the expected shape.
 */
public record Usage(
    @JsonProperty("prompt_tokens")     int promptTokens,
    @JsonProperty("completion_tokens") int completionTokens,
    @JsonProperty("total_tokens")      int totalTokens
) {
}
