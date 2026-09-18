package dev.pointsman.gateway.exception;

/**
 * The reservation was made, and the durable record that it was ADMITTED could not be written (slice S3, the reservation
 * manifest behind {@code pointsman.budget.manifest.enabled}). Refused BEFORE any provider dispatch, whatever
 * {@code pointsman.budget.failure-mode} says: with the manifest on, "ADMITTED is durable before dispatch" is the
 * guarantee, and a dispatch the manifest cannot account for would break it silently. The reservation is given back
 * to the counter through the ordinary refund seam (a real refund, not a manufactured one) and its rows stay PREPARED
 * as evidence for recovery, which holds them at their bound until it can resolve them.
 *
 * <p>503 with {@link ErrorCodes#ACCOUNTING_UNAVAILABLE}, the code the durable usage journal already answers with
 * when it cannot write an intent: the same class of failure, and the same advice - retry shortly.
 * Not retryable for the router: the cap belongs to the identity, so every arm is equally unrecordable.
 */
public class AdmissionUnrecordedException extends GatewayException {
    public AdmissionUnrecordedException(String failure) {
        super("Durable admission accounting is unavailable: the budget reservation was made but its ADMITTED record"
                        + " could not be written (" + failure + "). Refused before any provider dispatch; the reservation"
                        + " is returned and its evidence kept for recovery. Retry shortly.",
                null, null, 503, "service_unavailable", ErrorCodes.ACCOUNTING_UNAVAILABLE, null);
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
