package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A single choice delta in a streaming chunk.
 * The delta carries only the incremental content fragment, not the full message.
 * finish_reason is null on all chunks except the last ("stop" / "length").
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatChoiceDelta(
    int index,
    ChatMessage delta,
    @JsonProperty("finish_reason") String finishReason,
    Object logprobs
) {
    public ChatChoiceDelta(int index, ChatMessage delta, String finishReason) {
        this(index, delta, finishReason, null);
    }
}
