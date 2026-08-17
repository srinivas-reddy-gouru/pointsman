package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One entry of an assistant message's {@code tool_calls} — the model's request to invoke a tool.
 *
 * <p>The {@code id} is what makes the round trip work: the client runs the tool and sends the
 * result back as a {@code tool}-role {@link ChatMessage} whose {@code tool_call_id} matches. That
 * correlation is the client's to maintain, and it is the reason these fields must survive
 * DESERIALIZATION and not only serialization — the second turn of a tool conversation arrives at
 * the gateway carrying an assistant message the gateway itself emitted on the first.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ToolCall(String id, String type, FunctionCall function) {
}
