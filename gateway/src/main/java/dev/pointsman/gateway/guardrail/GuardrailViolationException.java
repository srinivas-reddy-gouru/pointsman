package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.exception.GatewayException;

/**
 * HTTP 400 — a request or response was rejected by a gateway guardrail (in {@code ENFORCE} mode).
 *
 * <p>Extends {@link GatewayException} so the existing {@code GatewayExceptionHandler} renders it as the
 * OpenAI error envelope with no new plumbing. Not retryable: the same prompt/response would be rejected
 * at every provider for the same reason (so {@code ModelRouter} never sees it — it's thrown around the
 * routing call, not inside a provider adapter).
 */
public class GuardrailViolationException extends GatewayException {

    private final String guardrailName;

    public GuardrailViolationException(String guardrailName, String message) {
        super("Request rejected by gateway guardrail [" + guardrailName + "]: " + message,
                null, null, 400, "invalid_request_error", dev.pointsman.gateway.exception.ErrorCodes.GUARDRAIL_VIOLATION, null);
        this.guardrailName = guardrailName;
    }

    public String getGuardrailName() {
        return guardrailName;
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
