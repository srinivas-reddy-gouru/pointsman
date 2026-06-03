package io.illg.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Represents a single message in the OpenAI chat format.
 * Used in both requests and non-streaming responses.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatMessage(String role, String content) {
}
