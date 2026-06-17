package io.illg.gateway.guardrail;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;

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
     */
    record Redact(ChatCompletionRequest request, ChatCompletionResponse response)
            implements GuardrailDecision {

        public static Redact request(ChatCompletionRequest request) {
            return new Redact(request, null);
        }

        public static Redact response(ChatCompletionResponse response) {
            return new Redact(null, response);
        }
    }
}
