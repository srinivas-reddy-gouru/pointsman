package dev.pointsman.gateway.exception;

/**
 * HTTP 502 {@code provider_error} - the provider refused to serve because the GATEWAY'S account
 * with it is out of money or quota (DeepSeek's HTTP 402 "Insufficient Balance", OpenAI's
 * {@code insufficient_quota} riding HTTP 429). An operator-side condition, never the caller's:
 * like {@link UpstreamAuthException} (the precedent), the caller sees a sanitized 502 while the
 * strategy layer logs the operator-action ERROR - a rate limit resolves itself; an empty account
 * does not, so this is the second condition where the gateway can do nothing and a human must act.
 *
 * <p>{@link #isRetryable()} is {@code false} for exactly one consumer: the breaker recording
 * predicate ({@code BreakerRecordingConfig.isRetryableFault}) - an empty wallet must not open the
 * circuit and keep the provider excluded after the account is topped up. The ladder still
 * advances (that is the OUTCOME's {@code advancesLadder}, not this flag), and eligibility is
 * handled cooldown-style by {@code ProviderCallOutcome.ProviderBillingExhausted}.
 */
public class ProviderBillingException extends GatewayException {

    public ProviderBillingException(String provider, String model, Throwable cause) {
        super("Provider '" + provider + "' cannot serve: the gateway's account balance or quota "
                + "with this provider is exhausted. Requests fall back to other providers until "
                + "an operator tops up the account.",
                provider, model, 502, "provider_error", ErrorCodes.PROVIDER_BILLING_EXHAUSTED, cause);
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
