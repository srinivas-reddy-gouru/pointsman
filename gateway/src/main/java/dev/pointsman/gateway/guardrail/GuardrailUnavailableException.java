package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.exception.GatewayException;

/**
 * HTTP 503 — an <b>ENFORCE</b> guardrail threw (its dependency down, its code buggy) and the request
 * was refused because the safety check <em>could not run</em> (GR-1, Ruling R: enforce fails closed).
 *
 * <p>Deliberately a DIFFERENT code ({@code guardrail_unavailable}) and status than
 * {@link GuardrailViolationException} ({@code guardrail_violation}, 400): "the safety check couldn't
 * run" is an operational, often-transient condition — retryable — while "content blocked by policy"
 * is terminal. Collapsing them would teach callers to retry policy blocks forever and abandon
 * transient outages. The message names the degradation truthfully and never claims the content was
 * blocked; it also never carries the underlying exception's message (content-safety, invariant #5).
 *
 * <p><b>The OUTPUT-stage wrinkle:</b> failing closed post-generation withholds a response the caller
 * was billed for. That is the correct trade (never leak un-checked content to save a generation) —
 * and this distinct code is what keeps it honest: the caller knows they were charged for a response
 * withheld by a degraded safety check, not rejected by policy.
 *
 * <p>Like its sibling, thrown around the routing call, never inside a provider adapter — so
 * {@code ModelRouter}'s retry ladder never sees it; {@link #isRetryable()} speaks to the CALLER.
 */
public class GuardrailUnavailableException extends GatewayException {

    private final String guardrailName;

    public GuardrailUnavailableException(String guardrailName) {
        super("Guardrail [" + guardrailName + "] could not run; the request was not processed "
                        + "(enforce mode fails closed - this is an operational condition, not a policy block)",
                null, null, 503, "guardrail_unavailable",
                dev.pointsman.gateway.exception.ErrorCodes.GUARDRAIL_UNAVAILABLE, null);
        this.guardrailName = guardrailName;
    }

    public String getGuardrailName() {
        return guardrailName;
    }

    @Override
    public boolean isRetryable() {
        return true;
    }
}
