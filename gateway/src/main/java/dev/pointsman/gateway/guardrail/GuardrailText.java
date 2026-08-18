package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ToolCall;

/**
 * T-4: what a guardrail rule actually has to read.
 *
 * <p>Rules scanned {@code message.content()}, which was the whole message right up until a message
 * could carry a tool call. In an agent loop the interesting text moves: the model emits
 * {@code function.arguments} — a JSON string it composed — and the client replays that assistant
 * message on the next turn. <b>A secret or a PII value rides in an agent loop inside those
 * arguments</b>, in a field no rule was looking at, on a message the client is echoing back.
 *
 * <p>A {@code tool}-role message needs nothing special here: its result is in {@code content()} and
 * is scanned as ordinary content, because it is ordinary content.
 *
 * <h2>Detection only — redaction inside arguments is deliberately NOT offered</h2>
 * <p>See {@link #toolArgumentsOf}. A redacting rule that rewrites a JSON argument string can
 * produce invalid JSON, and what a half-redacted tool call even MEANS is a ruling nobody has made.
 * So a redacting rule that matches inside tool arguments blocks and says why. Detection without a
 * safe mutation beats a mutation that corrupts the call.
 */
public final class GuardrailText {

    private GuardrailText() { }

    /** Message content plus any tool-call arguments — everything a rule must see. */
    public static String scannable(ChatMessage message) {
        if (message == null) {
            return "";
        }
        String args = toolArgumentsOf(message);
        if (args.isEmpty()) {
            return message.content() == null ? "" : message.content();
        }
        return (message.content() == null ? "" : message.content() + "\n") + args;
    }

    /**
     * Just the serialised {@code function.arguments} of this message's tool calls, newline-joined,
     * or empty when there are none.
     *
     * <p>Separated from {@link #scannable} so a REDACTING rule can ask the question it actually
     * needs answered: "did my match land in a region I cannot safely rewrite?" A rule that redacts
     * content must block rather than mutate when the answer is yes.
     */
    public static String toolArgumentsOf(ChatMessage message) {
        if (message == null || message.toolCalls() == null || message.toolCalls().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ToolCall call : message.toolCalls()) {
            if (call.function() != null && call.function().arguments() != null) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(call.function().arguments());
            }
        }
        return sb.toString();
    }

    /** Whether this message carries tool-call arguments that a mutator must not rewrite. */
    public static boolean hasUnrewritableToolArguments(ChatMessage message) {
        return !toolArgumentsOf(message).isEmpty();
    }
}
