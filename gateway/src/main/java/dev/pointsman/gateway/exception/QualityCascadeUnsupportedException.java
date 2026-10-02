package dev.pointsman.gateway.exception;

/**
 * HTTP 400 {@code quality_cascade_unsupported}: a request to a cascade group asked for something the cascade cannot
 * verify BEFORE release - a stream (its first bytes would leave before any verification) or declared tools (an
 * answer that is a tool call has no text to verify). Refused before any provider call, so nothing is billed. A client
 * that needs either uses a group without the cascade.
 */
public class QualityCascadeUnsupportedException extends GatewayException {

    public QualityCascadeUnsupportedException(String group, String what) {
        super("Cascade group '" + group + "' does not accept " + what + ": an answer is released only after it is "
                        + "verified, which a " + what + " request cannot wait for. Use a group without the cascade.",
                null, group, 400, "invalid_request_error", ErrorCodes.QUALITY_CASCADE_UNSUPPORTED, null);
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
