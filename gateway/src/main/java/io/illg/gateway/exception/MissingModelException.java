package io.illg.gateway.exception;

/**
 * HTTP 400 — the request omitted the required {@code model} parameter and no {@code illg.routing.default-tier}
 * is configured for the gateway to pick one. OpenAI-compatible message and error type, so existing
 * OpenAI clients see exactly what they expect.
 */
public class MissingModelException extends GatewayException {

    public MissingModelException() {
        super("you must provide a model parameter.", null, null, 400, "invalid_request_error", null);
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
