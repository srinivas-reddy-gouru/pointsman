package dev.pointsman.gateway.exception;

/**
 * HTTP 500 {@code invariant_breach} — Gate 2 fired (design stage 8, inv. 8): a concrete
 * deployment reached the pre-dispatch assertion while being outside A\*, RETIRED, or incapable of
 * requires(r). Gate 1 constructs the universe so this must never happen; a firing means a routing
 * bug escaped Gate 1 — the response is a 500 plus the {@code invariant_breach} alert metric,
 * NEVER a silent re-route (a silently "recovered" gate would hide the bug forever).
 */
public class GateTwoBreachException extends GatewayException {

    public GateTwoBreachException(String candidateId, String violation) {
        super("Routing invariant breach: candidate '" + candidateId + "' reached dispatch but "
                        + violation + ". This is a gateway bug — the request was refused, "
                        + "an alert was raised.",
                null, candidateId, 500, "api_error", ErrorCodes.INVARIANT_BREACH, null);
    }

    /** The breach is a bug, not a transient — retrying the same routing bug helps nobody. */
    @Override
    public boolean isRetryable() {
        return false;
    }
}
