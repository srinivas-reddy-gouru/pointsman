package io.illg.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * OpenAI-compatible non-streaming response body.
 * object is always "chat.completion"; created is epoch-seconds.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatCompletionResponse(
    String id,
    String object,
    long created,
    String model,
    List<ChatChoice> choices,
    Usage usage
) {
}
