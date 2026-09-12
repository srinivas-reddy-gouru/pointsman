package dev.pointsman.gateway.ratelimit;

/**
 * What the budget does when it cannot prove a request is under its cap (September 2026 review,
 * G10, ruling R9). {@code pointsman.budget.failure-mode}.
 *
 * <h2>Why this is an enum and not a boolean</h2>
 * Three widely used gateways encode this same choice with three different polarities - Kong's
 * {@code fault_tolerant=true} means allow, Envoy's {@code failure_mode_deny=false} means allow,
 * Gloo's {@code denyOnFail=false} means allow. A boolean here would be a coin flip for whoever
 * reads it next. The vocabulary is Envoy's, which is the one most operators have already seen.
 *
 * <h2>Why the default is DENY, when it is not the majority default for rate limits</h2>
 * The field splits the two questions, and so does this gateway. Rate limiting fails open almost
 * everywhere, because over-admitting is bounded: at worst N instances each allow one window's
 * traffic. A spend cap has no such bound - the overspend is whatever the traffic costs, and it
 * cannot be repaired afterwards. Envoy ships that asymmetry as opposite defaults in one codebase
 * (rate limiting open, authorization closed); Helicone ships it inside one worker (rate limits
 * open, usage limits closed); TensorZero and Bifrost both fail closed on cost. LiteLLM is the
 * outlier that defaults its budget enforcement open, and it still fails closed when its database
 * is unavailable.
 *
 * <p>The local argument is stronger than the census. The method that admits on an unprovable
 * budget is called {@code failClosedAdmit}, and {@code docs/gateway-controls.md} promised that
 * "money does not get a fail-open" long before this review. Denying was always the intent; the
 * ledger simply could not answer, and the gap was never named.
 *
 * <h2>What makes DENY safe as a default</h2>
 * It bites only when a cap ACTUALLY APPLIES to the request and cannot be proved. A request under
 * an identity with no cost cap configured is unaffected, because there is nothing about it to
 * prove - which is most self-hosted traffic, and every demo. Set {@code allow} to keep the
 * pre-review behaviour, in which an unanswerable cap is skipped and the request admitted.
 */
public enum BudgetFailureMode {

    /** Admit when the spend cannot be proved. The behaviour before the September 2026 review. */
    ALLOW,

    /** Refuse with a 503 when an applicable cap cannot be proved. The default. */
    DENY
}
