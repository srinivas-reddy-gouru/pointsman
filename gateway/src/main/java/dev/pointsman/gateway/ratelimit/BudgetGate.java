package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;

import java.util.List;

/**
 * REQ-S4-02 - the per-attempt gate the controller supplies to the {@code ModelRouter}: the request's
 * SECOND ADMISSION MOMENT. Two things happen per attempt, both against the picked arm's concrete
 * model: the budget reserve (B-1/B-2 - the reserve is the gate; a lost race is a
 * {@code BudgetReserved} rung) and the model-keyed rule reservation ({@code attemptForModel} - the
 * moment-two half of the two-moment admission model; a crossing is a {@code ModelRuleLimited}
 * rung). The name predates the second responsibility; the concept is the per-attempt gate.
 * Kept an interface with a {@link #NONE} no-op so the
 * router's many unit fixtures — and the Redis-off path — wire a gate that reserves nothing.
 *
 * <p>Stateful and request-scoped: it remembers the attempt that SERVED so a streaming serve can defer
 * its reconcile to stream completion (B-3, where the real token tally is known), while a sync serve
 * reconciles inline.
 */
public interface BudgetGate {

    /**
     * REQ-S4-01: reduce a RouteSet's candidates to the affordable subset, cheapest-first (best-effort;
     * the reserve is the real gate). {@code isTarget} passes through unfiltered — a named model has one
     * price; unaffordable is an honest 402 at reserve time, never a cross-model budget swap (inv. 10).
     */
    List<RouteCandidate> filterAffordable(List<RouteCandidate> candidates, boolean isTarget);

    /**
     * Pre-strategy ADVISORY narrowing from the model-rule refusal memory: drop arms whose
     * model a rule refused moments ago and whose time-to-room has not passed, so the strategy
     * stops re-picking an arm the gate will certainly eliminate. Reads REMEMBERED moment-two
     * verdicts only ({@link ModelRuleRefusalMemory}) - never the rules engine - and fails open:
     * it never empties the set (all-blocked returns the full list; {@link #reserve} stays the
     * sole enforcement point) and never touches a Target (its model rules resolved at
     * admission; substituting would break the pinned-model promise). Default: no memory.
     */
    default List<RouteCandidate> filterRuleBlocked(List<RouteCandidate> candidates, boolean isTarget) {
        return candidates;
    }

    /** fast-refusal v6 (12 Nov 2026): throws the refusal {@link #reserve} would throw for EVERY model, when the verdict
     *  has already decided it, so the router raises it before it resolves a route or reads a cooldown. Default: nothing
     *  is decided. */
    default void refuseIfDecided() {
    }

    /** Reserve budget for one attempt against {@code model}. The handle's reconcile/release the ladder drives. */
    Attempt reserve(String model);

    /** Reconcile whichever attempt SERVED (the deferred streaming path, B-3). No-op if none served. */
    void reconcileServing(long promptTokens, long completionTokens);
    default void reconcileServing(long promptTokens, long completionTokens, java.math.BigDecimal cost) {
        reconcileServing(promptTokens, completionTokens);
    }

    /** The tightest remaining balance this gate read (for the 402 body, REQ-S4-07). Empty = unlimited. */
    java.util.Optional<java.math.BigDecimal> remaining();

    /** The cheapest estimated cost among {@code models} (for the 402 body's "cheapest price"). */
    java.math.BigDecimal cheapestEstCost(List<String> models);

    /**
     * A model-keyed limit rule refused this arm (the post-selection recheck that makes model-keyed
     * rules real on group traffic - they resolve NULL at admission because the strategy has not
     * picked yet). {@code constraint} is the engine's own refusal label ({@code metric:level});
     * {@code retryAfterMillis} is the derived time-to-room when the crossing rule was a THROTTLE,
     * zero otherwise.
     */
    record ModelLimit(String constraint, long retryAfterMillis) { }

    /** One attempt's budget reservation. */
    interface Attempt {
        /** {@code false} = the reserve lost the race / is unaffordable → a {@code BudgetReserved} rung. */
        boolean allowed();

        /** Non-null = a model-keyed limit rule refused this arm: a pre-dispatch elimination that
         *  advances the ladder (the BudgetReserved shape; capacity/policy, never arm quality). */
        default ModelLimit modelLimit() {
            return null;
        }

        /** Charge this attempt's ACTUAL cost (tokens → the gate's bound-model price). B-2/B-4. */
        void reconcile(long promptTokens, long completionTokens);
        default void reconcile(long promptTokens, long completionTokens, java.math.BigDecimal cost) {
            reconcile(promptTokens, completionTokens);
        }

        /** Mark this the SERVING attempt but defer its reconcile (streaming: tokens known at stream end). */
        void markServingDeferred();

        /** Refund the estimate — an attempt reserved but never dispatched (unknown provider, gate breach). */
        void release();

        /**
         * AO-R2 (trust completion, 20 Oct 2026): the money THIS attempt reserved (its model's estimate at the pinned
         * prices, with the conservative image/tool multiplier when it applied) - the floor an untrusted booking of this
         * attempt may never settle below. Null when nothing was reserved (the no-op gate, a denied or model-limited
         * attempt); the booking then floors at the pinned full-rate price of the admitted amounts.
         */
        default java.math.BigDecimal reservedCost() {
            return null;
        }
    }

    // ── The no-op gate: reserves nothing, always allows (Redis-off / unit fixtures) ──

    Attempt ALLOWED = new Attempt() {
        @Override public boolean allowed() { return true; }
        @Override public void reconcile(long promptTokens, long completionTokens) { }
        @Override public void markServingDeferred() { }
        @Override public void release() { }
    };

    BudgetGate NONE = new BudgetGate() {
        @Override
        public List<RouteCandidate> filterAffordable(List<RouteCandidate> candidates, boolean isTarget) {
            return candidates;
        }

        @Override
        public Attempt reserve(String model) {
            return ALLOWED;
        }

        @Override
        public void reconcileServing(long promptTokens, long completionTokens) { }

        @Override
        public java.util.Optional<java.math.BigDecimal> remaining() {
            return java.util.Optional.empty();
        }

        @Override
        public java.math.BigDecimal cheapestEstCost(List<String> models) {
            return java.math.BigDecimal.ZERO;
        }
    };
}
