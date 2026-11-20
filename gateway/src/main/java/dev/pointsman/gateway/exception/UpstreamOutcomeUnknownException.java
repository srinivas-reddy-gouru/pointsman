package dev.pointsman.gateway.exception;

/**
 * HTTP 502 {@code upstream_outcome_unknown}: a send left the gateway, or may have, and its outcome is UNKNOWN - the
 * connection was reset or closed with no answer, the answer timed out (including a stream's first-chunk deadline), or
 * the answer could not be read and carried no provider status. The provider may have received the request and may be
 * generating (and billing) it.
 *
 * <p>Ambiguous-send rule (owner decision, 13 November 2026): such a request is never sent again - no same-provider
 * retry and no fallback hop - because a repeat can duplicate provider work, and no provider in the registry guarantees
 * deduplication. Only a send PROVEN not to have left ({@link ConnectionFailure#nothingWasSent}) is repeated. The
 * dispatch stays recorded UNKNOWN (operator exposure); the tenant is not charged for it and the request's reservations
 * are released.
 *
 * <p>Raised by the router before the first chunk only. After a stream's first event the established in-band stream
 * error applies unchanged. Never retryable: nothing in the ladder may take it as a reason to try another rung.
 */
public class UpstreamOutcomeUnknownException extends GatewayException {

    /** The fixed client message. No cause text: the cause is a transport failure whose text can name the provider's
     *  address, and the client needs only the delivery fact. */
    public static final String MESSAGE = "The provider may have received this request, but its outcome is unknown. "
            + "The gateway did not resend it to this or any other provider. Retrying may repeat work the provider "
            + "already did.";

    public UpstreamOutcomeUnknownException(String provider, String model, Throwable cause) {
        super(MESSAGE, provider, model, 502, "provider_error", ErrorCodes.UPSTREAM_OUTCOME_UNKNOWN, cause);
    }

    @Override
    public String logSafeMessage() {
        return MESSAGE;
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
