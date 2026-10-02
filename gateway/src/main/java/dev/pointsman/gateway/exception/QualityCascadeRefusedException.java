package dev.pointsman.gateway.exception;

/**
 * HTTP 502 {@code quality_cascade_unverified}: a cascade group produced no answer its deterministic verifier accepted
 * within the declared stages (one escalation at most), so nothing was released. The reason is a closed
 * {@code CascadeOutcome} token and is safe to return; no answer text, provider error or verifier detail is included.
 * Whatever was spent stays accounted: the primary stage settles to the tenant as a completed call, an escalation
 * stage settles to the operator account.
 */
public class QualityCascadeRefusedException extends GatewayException {

    private final String reason;

    public QualityCascadeRefusedException(String group, String reason) {
        super("Cascade group '" + group + "' produced no verified answer (" + reason + "). No unverified answer was "
                        + "released.", null, group, 502, "api_error", ErrorCodes.QUALITY_CASCADE_UNVERIFIED, null);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
