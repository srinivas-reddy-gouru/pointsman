package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.api.dto.ChatMessage;

import java.util.List;

/**
 * GR-3 Pack 1 — the shared text plumbing for the deterministic INPUT checks. Full-conversation is
 * the default (the batch plan's no-last-message-only ruling): checks run over ALL message contents
 * unless a rule is inherently positional ({@code ends-with} reads the last message).
 */
final class TextChecks {

    private TextChecks() { }

    /** Every non-null message content, in order. */
    static List<String> contents(List<ChatMessage> messages) {
        return messages == null ? List.of()
                : messages.stream().map(ChatMessage::content).filter(c -> c != null).toList();
    }

    /** The full conversation as one text (space-joined) — what the aggregate checks measure. */
    static String joined(List<ChatMessage> messages) {
        return String.join(" ", contents(messages));
    }

    /** The LAST message's content, or {@code ""} — the positional checks' target. */
    static String last(List<ChatMessage> messages) {
        List<String> c = contents(messages);
        return c.isEmpty() ? "" : c.get(c.size() - 1);
    }
}
