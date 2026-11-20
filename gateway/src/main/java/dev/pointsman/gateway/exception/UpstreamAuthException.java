package dev.pointsman.gateway.exception;

/**
 * HTTP 502 — the upstream provider rejected the <em>gateway's</em> credential (upstream 401/403).
 *
 * <p>Whose-fault matters here: the client's virtual key already passed the gateway's own auth
 * filter, so the failing credential is the operator's provider key (expired, revoked, mis-scoped) —
 * a server-side configuration problem. Surfacing it as 401 {@code authentication_error} would tell
 * the client <em>their</em> key is bad: SDKs treat 401 as terminal and users regenerate virtual keys
 * pointlessly. So the client sees <b>502 {@code provider_error}</b>.
 *
 * <p>The message is fixed and sanitized — provider 401 bodies embed a partially-redacted fragment of
 * the failing (operator's) key, which must never reach a client envelope - nor a log: the minting site in
 * {@link dev.pointsman.gateway.exception.strategy.AbstractProviderExceptionStrategy} logs the page-someone
 * line at ERROR with the upstream status and the {@link ProviderErrorSummary}, never the body.
 *
 * <p><b>Chain-advancing:</b> every provider in the fallback chain authenticates with its own
 * credential, so one provider rejecting the gateway's key says nothing about the next —
 * {@link #isRetryable()} is {@code true} and the router advances. (Replaces the old
 * {@code AuthenticationException}, whose {@code isRetryable()=false} broke the chain at the first
 * upstream 401 even though its javadoc claimed the chain continued.) If every provider rejects its
 * credential, the chain exhausts and the client still receives a 502 — never a 401.
 */
public class UpstreamAuthException extends GatewayException {

    public UpstreamAuthException(String provider, String model, Throwable cause) {
        super("Provider '" + provider + "' rejected the gateway's credentials - this is a gateway "
                        + "configuration issue, not a problem with your API key.",
                provider, model, 502, "provider_error", ErrorCodes.PROVIDER_AUTH_MISCONFIGURED, cause);
    }

    /** Advance the chain: the next candidate authenticates with a different (its own) credential. */
    @Override
    public boolean isRetryable() { return true; }
}
