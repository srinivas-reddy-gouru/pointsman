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
 *
 * <h2>{@code index} is a STREAMING-only field</h2>
 * <p>OpenAI omits it from a complete {@code tool_calls} array and requires it on streaming deltas,
 * where it is the key a client joins fragments by: the first delta for a call carries
 * {@code index}, {@code id} and {@code function.name}, and every continuation carries
 * {@code index} plus a partial {@code function.arguments} string. Nullable and
 * {@code NON_NULL}-omitted, so the sync shape stays exactly OpenAI's.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ToolCall(String id, String type, FunctionCall function, Integer index) {

    /** The complete (non-streaming) form — no index, which is OpenAI's sync shape. */
    public ToolCall(String id, String type, FunctionCall function) {
        this(id, type, function, null);
    }
}
