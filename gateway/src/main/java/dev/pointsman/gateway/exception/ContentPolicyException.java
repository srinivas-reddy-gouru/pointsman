package dev.pointsman.gateway.exception;

/**
 * HTTP 400 — the request was rejected by the provider's content safety filters.
 *
 * <p>Not retryable: the same prompt will be flagged at every major provider (OpenAI,
 * Anthropic, and Google all enforce comparable safety policies). Retrying would just
 * waste quota and add latency before returning the same error.
 */
public class ContentPolicyException extends GatewayException {

    public ContentPolicyException(String provider, String model, Throwable cause) {
        super(
            "Request rejected by content policy at provider '" + provider + "'",
            provider, model, 400, "content_policy_violation", ErrorCodes.CONTENT_POLICY_VIOLATION, cause);
    }

    @Override
    public boolean isRetryable() { return false; }
}
