package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.GuardrailText;

import java.util.List;

/**
 * GR-3 Pack 1 — the shared text plumbing for the deterministic INPUT checks. Full-conversation is
 * the default (the batch plan's no-last-message-only ruling): checks run over ALL message contents
 * unless a rule is inherently positional ({@code ends-with} reads the last message).
 *
 * <p>Review finding 8.6: {@link #joined} reads {@link GuardrailText#scannable} - content PLUS any
 * tool-call arguments - because it is what the three external moderation vendors and the aggregate
 * checks read, and a client replays the assistant's tool call on turn two of an agent loop. Mapping
 * {@code content()} alone made that echoed message invisible to six rules at once. {@link #last}
 * stays on content: the positional check asks how the prose ends, and a JSON argument string has
 * no ending worth asserting on.
 */
final class TextChecks {

    private TextChecks() { }

    /** Every message's scannable text (content plus tool-call arguments), non-empty, in order. */
    static List<String> contents(List<ChatMessage> messages) {
        return messages == null ? List.of()
                : messages.stream().map(GuardrailText::scannable).filter(c -> !c.isEmpty()).toList();
    }

    /** The full conversation as one text (space-joined) — what the aggregate checks measure. */
    static String joined(List<ChatMessage> messages) {
        return String.join(" ", contents(messages));
    }

    /** The LAST message's prose content, or {@code ""} — the positional checks' target. */
    static String last(List<ChatMessage> messages) {
        if (messages == null) {
            return "";
        }
        List<String> c = messages.stream().map(ChatMessage::content).filter(x -> x != null).toList();
        return c.isEmpty() ? "" : c.get(c.size() - 1);
    }
}
