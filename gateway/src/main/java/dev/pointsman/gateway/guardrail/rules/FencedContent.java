package dev.pointsman.gateway.guardrail.rules;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GR-3 Pack 2 — fence handling shared by the output checks: a model that answers with JSON inside a
 * markdown fence (```json … ```) is answering WITH JSON — the Portkey behavior the plan adopts.
 * {@link #jsonPayload} returns the first fenced block's body when one exists, else the raw text.
 */
final class FencedContent {

    private FencedContent() { }

    private static final Pattern FENCE =
            Pattern.compile("```(?:([A-Za-z0-9_+-]+)\\s*)?\\n(.*?)```", Pattern.DOTALL);

    /** The candidate JSON text: the first fenced block's body if fenced, else the raw content. */
    static String jsonPayload(String content) {
        if (content == null) {
            return "";
        }
        Matcher m = FENCE.matcher(content);
        if (m.find()) {
            return m.group(2).strip();
        }
        return content.strip();
    }

    /** True when the content contains a fenced code block; {@code language} (nullable) narrows it. */
    static boolean containsCodeFence(String content, String language) {
        if (content == null) {
            return false;
        }
        Matcher m = FENCE.matcher(content);
        while (m.find()) {
            if (language == null || language.isBlank()
                    || language.equalsIgnoreCase(m.group(1) == null ? "" : m.group(1))) {
                return true;
            }
        }
        return false;
    }
}
