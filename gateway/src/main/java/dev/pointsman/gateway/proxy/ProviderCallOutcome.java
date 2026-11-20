package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.exception.BadGatewayException;
import dev.pointsman.gateway.exception.ContentPolicyException;
import dev.pointsman.gateway.exception.ContextWindowExceededException;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.InvalidRequestException;
import dev.pointsman.gateway.exception.ModelNotFoundException;
import dev.pointsman.gateway.exception.ProviderTimeoutException;
import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.exception.UpstreamAuthException;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

/**
 * REQ-S9-01 — the one sealed outcome taxonomy the fallback ladder consults. Deliberately a
 * <b>classifier over {@link GatewayException}</b>, not a second per-adapter mapping: the
 * per-adapter work already lives in the {@code exception/strategy} layer (every provider error is
 * a typed {@code GatewayException} before the router sees it), and a parallel taxonomy would
 * drift from it (Phase-0 V-13 ruling). One function, {@link #classify}, total over
 * {@code Throwable}.
 *
 * <p>Semantics per subtype (REQ-S9-02/04):
 * <ul>
 *   <li>{@link Transient} — timeout / connection / reset: eligible for the same-deployment
 *       bounded retry (rung 0 = the existing Resilience4j Retry) and the ladder.</li>
 *   <li>{@link RateLimited} — 429: cooldown the provider (R-A: provider granularity this slice)
 *       and advance.</li>
 *   <li>{@link UpstreamServerError} — 5xx, provider-auth misconfig, and every UNMAPPED error
 *       (fail toward availability; {@code unmapped=true} feeds the drift metric): cooldown +
 *       advance.</li>
 *   <li>{@link ModelNotFoundUpstream} — routable (inv. 4) + a registry-suspect drift event.</li>
 *   <li>{@link CapabilityMismatchUpstream} — the provider rejected a capability the registry
 *       claimed: advance + drift event on the CLAIM. Detection is a conservative message-pattern
 *       match over provider 400s (no strategy maps this today — Phase-0 finding).</li>
 *   <li>{@link ContextLengthExceeded} — its OWN chain: next E(r) member with a STRICTLY larger
 *       context window (overrides rung order). Note the underlying exception is
 *       {@code isRetryable()=false} (pre-ladder semantics: same prompt, same provider, same
 *       result) — the ladder deliberately overrides that verdict because a LARGER-window model
 *       is not "the same" retry.</li>
 *   <li>{@link NonRetryableCallerError} — the caller's own error (malformed request, content
 *       policy): fail fast, NO ladder, NO bandit penalty — the caller's mistake must not teach
 *       the router the arm is bad.</li>
 * </ul>
 */
public sealed interface ProviderCallOutcome {

    GatewayException cause();

    /** The ladder may advance past this failure (everything except the caller's own error). */
    default boolean advancesLadder() {
        return !(this instanceof NonRetryableCallerError);
    }

    /** The failed arm receives the error penalty (REQ-S9-07) — never for the caller's error, and never
     *  for a budget reserve race, a model-keyed rule crossing, a provider RATE LIMIT, or an
     *  EXHAUSTED PROVIDER ACCOUNT (the model isn't at fault; policy/contention/capacity is not
     *  the arm's quality - a 429 produced NO answer, not a bad one, and the binarization made
     *  the penalty deterministic: Bernoulli(0.0) always draws zero, a reliable beta += 1 per
     *  429. Billing is the purest of the four capacity facts AND a fact about the ACCOUNT, not
     *  the model - learning anything about the arm from it is doubly wrong. Eligibility while
     *  limited stays quality-blind via the cooldown and the breaker). Transient faults and 5xx
     *  keep the penalty: there the arm's own health IS what failed - the signal R3 exists for.
     *
     *  RULED, not accidental: {@link ContextLengthExceeded} KEEPS the penalty. Unlike a wallet,
     *  a rate limit, or a budget race, a too-small window is a DURABLE fact about this model
     *  against this tenant's traffic - exactly the model-vs-workload fit the sampler exists to
     *  learn (the reward keys on tenant and task type, so a long-prompt tenant SHOULD drift off
     *  small-window arms). The ascending-window chain serves the immediate request, and the
     *  condition only reaches the ladder when the registry omits the window - a declared window
     *  refuses pre-flight at zero cost - so the penalty is confined to the undeclared-window
     *  state whose real fix is declaring it. Pinned in ProviderCallOutcomeSemanticsTest. */
    default boolean penalizesArm() {
        return !(this instanceof NonRetryableCallerError) && !(this instanceof BudgetReserved)
                && !(this instanceof ModelRuleLimited) && !(this instanceof RateLimited)
                && !(this instanceof ProviderBillingExhausted) && !(this instanceof CoolingDown)
                && !(this instanceof ConfigurationChanged);
    }

    /** REQ-S4-07 (B-7): a candidate eliminated for BUDGET, not health — the terminal error is a 402,
     *  not a 503. A request that more budget would satisfy must never present as unavailable. */
    default boolean eliminatedForBudget() {
        return this instanceof BudgetReserved;
    }

    /**
     * Pause the provider before advancing — {@link RateLimited} ONLY. Deliberate deviation from
     * REQ-S9-04's literal "RateLimited/UpstreamServerError → cooldown" (FLAGGED): under R-A's
     * provider-level granularity, an immediate cooldown on a single 5xx cools the WHOLE provider
     * and makes ladder rungs 2–5 unwalkable for same-provider siblings (caught by T-8's first
     * run). A 429 is genuinely provider-scoped (their limiter), so it cools; a 5xx feeds the
     * CIRCUIT BREAKER instead — the existing threshold-based 5xx health mechanism
     * ({@code BreakerRecordingConfig} already records retryable faults) — which trips on a
     * pattern, not one blip. Deployment-granular cooldown is the S7 refinement.
     */
    default boolean cooldownsProvider() {
        // Billing exhaustion cools like a rate limit rather than feeding the breaker: the
        // cooldown's probe clock re-checks the provider and heals the moment the account is
        // topped up, where an OPEN breaker would keep excluding it after the fix.
        return this instanceof RateLimited || this instanceof ProviderBillingExhausted;
    }

    /** Registry-suspect drift event: upstream disagrees with the snapshot's claim. */
    default boolean emitsDriftEvent() {
        return this instanceof ModelNotFoundUpstream || this instanceof CapabilityMismatchUpstream;
    }

    record Transient(GatewayException cause) implements ProviderCallOutcome { }

    record RateLimited(GatewayException cause) implements ProviderCallOutcome { }

    /** {@code unmapped=true} → the error escaped the strategy layer entirely (drift metric). */
    record UpstreamServerError(GatewayException cause, boolean unmapped) implements ProviderCallOutcome { }

    record ModelNotFoundUpstream(GatewayException cause) implements ProviderCallOutcome { }

    record CapabilityMismatchUpstream(GatewayException cause) implements ProviderCallOutcome { }

    record ContextLengthExceeded(GatewayException cause) implements ProviderCallOutcome { }

    /**
     * The GATEWAY'S account with the provider is out of money or quota (DeepSeek 402
     * "Insufficient Balance"; OpenAI {@code insufficient_quota} on 429). The purest capacity
     * fact in the taxonomy - and a fact about the ACCOUNT, not the model - so it never
     * penalizes, cools the deployment down like a rate limit (probes resume on the cooldown
     * clock and heal the moment the account is topped up), and never feeds the breaker
     * (the exception's {@code isRetryable()=false} keeps it out of the recording predicate:
     * an open circuit would keep excluding the provider AFTER the top-up).
     */
    record ProviderBillingExhausted(dev.pointsman.gateway.exception.ProviderBillingException cause)
            implements ProviderCallOutcome { }

    record NonRetryableCallerError(GatewayException cause) implements ProviderCallOutcome { }

    /**
     * REQ-S4-02 (B-1): the atomic budget reserve lost a race (a concurrent request emptied the balance
     * between the affordability filter's read and this reserve). A PRE-dispatch condition — no provider
     * call happened — so {@link #cause()} is {@code null}. Advances the ladder to the next-cheapest
     * affordable model; never penalizes the arm; flags the terminal error as a 402 (B-7).
     */
    record BudgetReserved(String model) implements ProviderCallOutcome {
        @Override
        public GatewayException cause() {
            return null;   // pre-dispatch: nothing was called, nothing threw
        }
    }

    /**
     * A MODEL-KEYED limit rule refused this arm at the post-selection recheck (group traffic;
     * a Target's model rules matched at admission instead). PRE-dispatch like
     * {@link BudgetReserved} and with the same reward posture: the ladder advances, the arm is
     * never penalized - the operator's cap is policy about capacity and spend, not evidence
     * about the arm's quality. {@code constraint} is the engine's refusal label
     * ({@code metric:level}); {@code retryAfterMillis} carries a THROTTLE crossing's derived
     * time-to-room (zero otherwise) and rides the terminal 429's Retry-After when no arm remains.
     */
    record ModelRuleLimited(String model, String constraint, long retryAfterMillis)
            implements ProviderCallOutcome {
        @Override
        public GatewayException cause() {
            return null;   // pre-dispatch: nothing was called, nothing threw
        }
    }

    /**
     * v1 qualification gate 4 (Q04.13, 25 September 2026): the deployment is still cooling from a provider's 429
     * (every outbound key of it, for as long as the provider's Retry-After asked) and the ladder has a healthy
     * alternative, so this attempt is NOT SENT - the provider asked for a pause and gets it. PRE-dispatch like
     * {@link BudgetReserved}: advances the ladder, never penalizes the arm, never extends the cooldown. Measured before:
     * a directly named model with an explicit fallback sent every request's first attempt to the cooling provider
     * (12 of 12 inside a five-second Retry-After), because the health filter returns the whole candidate list when all
     * of it is unavailable and a named model has a single deployment.
     */
    record CoolingDown(String deploymentId) implements ProviderCallOutcome {
        @Override
        public GatewayException cause() {
            return null;   // pre-dispatch: nothing was called, nothing threw
        }
    }

    /**
     * Campaign 73 (Review 72 F2): the registry changed between the routing decision and this attempt's serialization,
     * so the adapter refused it before sending (the decision judged a configuration this attempt would not have sent).
     * PRE-dispatch like {@link CoolingDown}: advances the ladder (within the decision's constraint), never penalizes the
     * arm, never cools, never feeds the breaker.
     */
    record ConfigurationChanged(GatewayException cause) implements ProviderCallOutcome { }

    /** The short label used in disclosure ({@code X-Model-Resolution: fallback(..., <label>)}). */
    default String label() {
        return switch (this) {
            case Transient t -> "transient";
            case RateLimited r -> "rate_limited";
            case UpstreamServerError u -> "upstream_error";
            case ModelNotFoundUpstream m -> "model_not_found_upstream";
            case CapabilityMismatchUpstream c -> "capability_mismatch";
            case ContextLengthExceeded c -> "context_length";
            case ProviderBillingExhausted b -> "billing_exhausted";
            case NonRetryableCallerError n -> "caller_error";
            case BudgetReserved b -> "budget";
            case ModelRuleLimited m -> "model_limited";
            case CoolingDown c -> "cooling_down";
            case ConfigurationChanged c -> "configuration_changed";
        };
    }

    // ── THE classifier (total; REQ-S9-01) ─────────────────────────────────────

    static ProviderCallOutcome classify(Throwable raw, String provider, String model) {
        if (raw instanceof TimeoutException) {
            // The reactor first-chunk stall timeout (REQ-S9-05) surfaces as a bare
            // j.u.c.TimeoutException — a stalled stream IS a Transient, not an unmapped error.
            return new Transient(new dev.pointsman.gateway.exception.ProviderTimeoutException(
                    provider, model, raw));
        }
        if (raw instanceof GatewayException changed && dev.pointsman.gateway.routing.AttemptBinding.isConfigurationChanged(raw)) {
            return new ConfigurationChanged(changed);
        }
        if (!(raw instanceof GatewayException ge)) {
            // Escaped the strategy layer entirely — availability default + drift accounting.
            return new UpstreamServerError(new BadGatewayException(provider, model, raw), true);
        }
        return switch (ge) {
            case ProviderTimeoutException t -> new Transient(t);
            case RateLimitException r -> new RateLimited(r);
            case ModelNotFoundException m -> new ModelNotFoundUpstream(m);
            case ContextWindowExceededException c -> new ContextLengthExceeded(c);
            case dev.pointsman.gateway.exception.ProviderBillingException b -> new ProviderBillingExhausted(b);
            case ContentPolicyException p -> new NonRetryableCallerError(p);
            case ProviderUnavailableException u -> new UpstreamServerError(u, false);
            case UpstreamAuthException a ->
                    // OUR credential for this provider is broken — an operator problem, not the
                    // caller's: advance (another provider may serve) + cooldown (stop hammering).
                    new UpstreamServerError(a, false);
            case InvalidRequestException i -> looksLikeCapabilityRejection(i)
                    ? new CapabilityMismatchUpstream(i)
                    : new NonRetryableCallerError(i);
            case BadGatewayException b -> hasConnectionCause(b)
                    ? new Transient(b)
                    : new UpstreamServerError(b, false);
            // Any other GatewayException (gateway-side types shouldn't reach the ladder; safety
            // net honors the existing taxonomy's own verdict rather than inventing one).
            default -> ge.isRetryable()
                    ? new UpstreamServerError(ge, false)
                    : new NonRetryableCallerError(ge);
        };
    }

    /**
     * Conservative capability-rejection sniff over a provider 400: a support-negation word AND a
     * capability noun. Anything that doesn't match both stays the caller's error — a false
     * "capability drift" event is worse than a missed one (it accuses the registry).
     */
    private static boolean looksLikeCapabilityRejection(GatewayException ge) {
        String text = (ge.getMessage() == null ? "" : ge.getMessage())
                + " " + (ge.getCause() == null || ge.getCause().getMessage() == null
                        ? "" : ge.getCause().getMessage());
        String lower = text.toLowerCase(Locale.ROOT);
        boolean negated = lower.contains("does not support") || lower.contains("not supported")
                || lower.contains("unsupported") || lower.contains("cannot process")
                || lower.contains("no support for");
        boolean capability = lower.contains("image") || lower.contains("vision")
                || lower.contains("audio") || lower.contains("tool") || lower.contains("function")
                || lower.contains("multimodal") || lower.contains("modality")
                || lower.contains("json_mode") || lower.contains("structured output");
        return negated && capability;
    }

    private static boolean hasConnectionCause(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof IOException || c instanceof TimeoutException) {
                return true;
            }
            String name = c.getClass().getSimpleName();
            if (name.contains("WebClientRequestException") || name.contains("ConnectException")) {
                return true;
            }
        }
        return false;
    }
}
