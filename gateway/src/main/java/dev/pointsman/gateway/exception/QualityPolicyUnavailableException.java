package dev.pointsman.gateway.exception;

/**
 * HTTP 503 {@code quality_policy_unavailable}: a {@code quality-guarded} group cannot serve this request inside its
 * boundary - no policy was ever loaded, no profile covers the group, or neither a qualified model nor any model in
 * the declared baseline chain survived the existing permission, capability, health and budget filters. The request
 * is refused rather than served by a model the policy never approved. The reason is a closed token
 * ({@code policy_absent}, {@code no_profile}, {@code no_eligible_baseline}) and is safe to return.
 */
public class QualityPolicyUnavailableException extends GatewayException {

    private final String reason;

    public QualityPolicyUnavailableException(String group, String reason) {
        super("Quality-guarded group '" + group + "' cannot serve this request inside its quality policy ("
                        + reason + "). No unqualified model was substituted.",
                null, group, 503, "service_unavailable", ErrorCodes.QUALITY_POLICY_UNAVAILABLE, null);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }

    /** Another provider cannot fix a missing policy; the ladder must not walk away from it. */
    @Override
    public boolean isRetryable() {
        return false;
    }
}
