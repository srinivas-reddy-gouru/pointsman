package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A single completion choice in a non-streaming response.
 * finish_reason is null during intermediate processing; "stop" / "length" in the final response.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatChoice(
    int index,
    ChatMessage message,
    @JsonProperty("finish_reason") String finishReason,
    Object logprobs
) {
    public ChatChoice(int index, ChatMessage message, String finishReason) {
        this(index, message, finishReason, null);
    }
}
