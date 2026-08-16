package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;

/**
 * The outcome of a {@link Guardrail} inspecting a request or response.
 *
 * <ul>
 *   <li>{@link Allow} — pass through unchanged.</li>
 *   <li>{@link Block} — reject (in {@code ENFORCE} mode → OpenAI-shaped 4xx via
 *       {@link GuardrailViolationException}).</li>
 *   <li>{@link Redact} — replace the request/response with a transformed copy and continue.</li>
 * </ul>
 */
public sealed interface GuardrailDecision
        permits GuardrailDecision.Allow, GuardrailDecision.Block, GuardrailDecision.Redact {

    /** Shared singleton for the common "nothing to do" outcome. */
    Allow ALLOW = new Allow();

    record Allow() implements GuardrailDecision { }

    /** {@code message} is shown to the client; never put the offending content (PII/secret) in it. */
    record Block(String code, String message) implements GuardrailDecision { }

    /**
     * A transformed copy to continue with. At {@link Stage#INPUT} only {@code request} is set; at
     * {@link Stage#OUTPUT} only {@code response}. The engine applies whichever is relevant.
     *
     * <p>GR-2 (Ruling G-B): {@code count} is the number of redacted entities, disclosed to the
     * caller as {@code transformed=<rule>:<count>} — counts, never content.
     * {@link GuardrailOutcome#UNKNOWN_COUNT} means the rule didn't report one (the pre-GR-2
     * factories); it is disclosed as the bare rule name, never a fabricated number. New rules
     * should use the counted factories.
     */
    record Redact(ChatCompletionRequest request, ChatCompletionResponse response, int count)
            implements GuardrailDecision {

        /** Pre-GR-2 shape (count unknown) — kept so existing direct constructions compile. */
        public Redact(ChatCompletionRequest request, ChatCompletionResponse response) {
            this(request, response, GuardrailOutcome.UNKNOWN_COUNT);
        }

        public static Redact request(ChatCompletionRequest request) {
            return new Redact(request, null);
        }

        /** Counted INPUT redaction: {@code count} = redacted entities (Ruling G-B). */
        public static Redact request(ChatCompletionRequest request, int count) {
            return new Redact(request, null, count);
        }

        public static Redact response(ChatCompletionResponse response) {
            return new Redact(null, response);
        }

        /** Counted OUTPUT redaction: {@code count} = redacted entities (Ruling G-B). */
        public static Redact response(ChatCompletionResponse response, int count) {
            return new Redact(null, response, count);
        }
    }
}
