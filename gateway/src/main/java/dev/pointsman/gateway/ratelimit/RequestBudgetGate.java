package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.Requirements;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The request-scoped {@link BudgetGate} (REQ-S4-02): one per request, bound to the identity, the
 * request's estimate, and the pinned snapshot. Since the columns retired, THE RULES' COST VERDICT
 * IS THE GATE - decided once at the attempt-time atomic reservation and carried here; the gate's
 * own job is the money OBSERVABILITY the per-attempt seams always emitted ({@code budget.reserved}
 * / {@code budget.reconciled} / {@code budget.released} span events, the unbilled-attempt drift
 * metric) and the 402's numbers (cheapest estimate + the rule counters' remaining balance).
 *
 * <p><b>Fail-closed survives the columns (B-8).</b> When the counter store was unreachable the
 * rules yield no verdict; rate limits fail open, but SPEND MUST NEVER RUN UNBOUNDED - so the gate
 * validates against the durable ledger via {@link BudgetOracle} and admits only if that says the
 * identity is still under cap, firing {@code pointsman_budget_failclosed_active} so the degraded
 * posture is operator-visible.
 *
 * <p>Per-attempt correctness: each {@link Attempt} settles <b>exactly once</b> (B-6 guard). A
 * failed attempt that reports no usage counts on the drift metric (REQ-S4-04); the money itself
 * reconciles on the rule counters at the request's exits, not here.
 */
public final class RequestBudgetGate implements BudgetGate {

    private static final Logger log = LoggerFactory.getLogger(RequestBudgetGate.class);

    private final AffordabilityFilter affordability;
    private final MeterRegistry meters;
    private final IdentityBundle bundle;
    private final Requirements requirements;
    private final RegistrySnapshot snapshot;
    private final long estPromptTokens;
    private final long estOutputTokens;
    private final Optional<BigDecimal> tightestRemaining;
    private final dev.pointsman.gateway.observability.GatewayTracing tracing;
    private final RuleCostVerdict ruleVerdict;
    private final boolean storeErrored;
    private final BudgetOracle oracle;

    /** R9: what to do when an applicable cap cannot be proved. Default DENY; see the enum. */
    private final BudgetFailureMode failureMode;
    private final AtomicReference<Attempt> serving = new AtomicReference<>();
    /** The model-keyed recheck (null engine = off): see {@link #reserve}. */
    private final LimitRuleEngine engine;
    private final dev.pointsman.gateway.core.scope.ScopePath scopePath;
    /** The model admission already resolved rules for (a Target's), or null for a group request.
     *  The gate consults the engine for any arm whose model DIFFERS from this - a group's every
     *  arm, and a Target's LADDER HOPS (a fallback arm's model-keyed rules were never matched at
     *  admission, which saw only the original model) - and skips the arm admission covered, so
     *  nothing is ever reserved twice. */
    private final String admissionModel;
    /** The caller-declared session, threaded so composite rules (applies_when session AND model,
     *  or count_by session on a model-keyed rule) resolve at the gate - without it they matched
     *  in NEITHER moment: admission had the session but no model, the gate had the model but no
     *  session. The session HALT stays admission's job alone. */
    private final String sessionId;

    public RequestBudgetGate(AffordabilityFilter affordability, MeterRegistry meters,
                             IdentityBundle bundle, Requirements requirements, RegistrySnapshot snapshot,
                             long estPromptTokens, long estOutputTokens,
                             Optional<BigDecimal> tightestRemaining,
                             dev.pointsman.gateway.observability.GatewayTracing tracing,
                             RuleCostVerdict ruleVerdict, boolean storeErrored, BudgetOracle oracle) {
        this(affordability, meters, bundle, requirements, snapshot, estPromptTokens, estOutputTokens,
                tightestRemaining, tracing, ruleVerdict, storeErrored, oracle, null, null, null, null,
                BudgetFailureMode.DENY);
    }

    /**
     * The full shape, with the model-keyed recheck. {@code admissionModel} is the model admission
     * resolved rules for (a Target's resolved id), or null for a group request - see the field.
     */
    public RequestBudgetGate(AffordabilityFilter affordability, MeterRegistry meters,
                             IdentityBundle bundle, Requirements requirements, RegistrySnapshot snapshot,
                             long estPromptTokens, long estOutputTokens,
                             Optional<BigDecimal> tightestRemaining,
                             dev.pointsman.gateway.observability.GatewayTracing tracing,
                             RuleCostVerdict ruleVerdict, boolean storeErrored, BudgetOracle oracle,
                             LimitRuleEngine engine,
                             dev.pointsman.gateway.core.scope.ScopePath scopePath,
                             String admissionModel, String sessionId) {
        this(affordability, meters, bundle, requirements, snapshot, estPromptTokens, estOutputTokens,
                tightestRemaining, tracing, ruleVerdict, storeErrored, oracle, engine, scopePath,
                admissionModel, sessionId, BudgetFailureMode.DENY);
    }

    /** The full shape, with R9's outage posture. */
    public RequestBudgetGate(AffordabilityFilter affordability, MeterRegistry meters,
                             IdentityBundle bundle, Requirements requirements, RegistrySnapshot snapshot,
                             long estPromptTokens, long estOutputTokens,
                             Optional<BigDecimal> tightestRemaining,
                             dev.pointsman.gateway.observability.GatewayTracing tracing,
                             RuleCostVerdict ruleVerdict, boolean storeErrored, BudgetOracle oracle,
                             LimitRuleEngine engine,
                             dev.pointsman.gateway.core.scope.ScopePath scopePath,
                             String admissionModel, String sessionId,
                             BudgetFailureMode failureMode) {
        this.failureMode = failureMode == null ? BudgetFailureMode.DENY : failureMode;
        this.engine = engine;
        this.scopePath = scopePath;
        this.admissionModel = admissionModel;
        this.sessionId = sessionId;
        this.affordability = affordability;
        this.meters = meters;
        this.bundle = bundle;
        this.requirements = requirements;
        this.snapshot = snapshot;
        this.estPromptTokens = estPromptTokens;
        this.estOutputTokens = estOutputTokens;
        this.tightestRemaining = tightestRemaining == null ? Optional.empty() : tightestRemaining;
        this.tracing = tracing == null ? dev.pointsman.gateway.observability.GatewayTracing.disabled() : tracing;
        this.ruleVerdict = ruleVerdict == null ? RuleCostVerdict.UNSPOKEN : ruleVerdict;
        this.storeErrored = storeErrored;
        this.oracle = oracle;
    }

    /**
     * The pre-strategy refusal-memory narrowing (the eligibility half of the two-moment model).
     * Reads ONLY {@link ModelRuleRefusalMemory} - remembered moment-two verdicts, plain map
     * lookups, no rules engine, no Redis - which is what reconciles this with the ruling
     * against a rules-aware route filter. Advisory and fail-open both ways: all-blocked
     * returns the full set (the gate still decides), and a dropped arm is VISIBLY excluded
     * (counter + span event) so a memory-quiet arm never masquerades as sampler behavior -
     * the excluded-vs-unexplored obligation. Targets pass untouched: their model rules
     * resolved at admission and the pinned-model promise refuses honestly, never substitutes.
     */
    @Override
    public List<RouteCandidate> filterRuleBlocked(List<RouteCandidate> candidates, boolean isTarget) {
        if (isTarget || engine == null || scopePath == null || candidates.size() < 2) {
            return candidates;
        }
        ModelRuleRefusalMemory memory = engine.refusalMemory();
        List<RouteCandidate> open = new java.util.ArrayList<>(candidates.size());
        List<String> excluded = new java.util.ArrayList<>(0);
        for (RouteCandidate candidate : candidates) {
            if (blockedByMemory(memory, candidate.model())) {
                excluded.add(candidate.model());
            } else {
                open.add(candidate);
            }
        }
        if (excluded.isEmpty() || open.isEmpty()) {
            return candidates;   // nothing to drop, or advisory fail-open: the full set stands
        }
        for (String model : excluded) {
            meters.counter("pointsman.limits.model_rule_excluded", "model", model).increment();
        }
        tracing.eventCurrent("limit.model_rule_excluded",
                "pointsman.limits.excluded_models", String.join(",", excluded));
        return List.copyOf(open);
    }

    /** Probe: each scope node on the request's path, with and without the session - the two key
     *  shapes the engine writes. Pure string building and map reads; never the rules engine. */
    private boolean blockedByMemory(ModelRuleRefusalMemory memory, String model) {
        for (dev.pointsman.gateway.core.scope.ScopeRef ref : scopePath.fromTargetToRoot()) {
            String token = ref.id().toString();
            if (memory.blocked(ModelRuleRefusalMemory.key(token, model, null))) {
                return true;
            }
            if (sessionId != null
                    && memory.blocked(ModelRuleRefusalMemory.key(token, model, sessionId))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public List<RouteCandidate> filterAffordable(List<RouteCandidate> candidates, boolean isTarget) {
        if (isTarget) {
            return candidates;   // one price; unaffordable is an honest 402 at reserve time (inv. 10)
        }
        return affordability.affordable(candidates, requirements, snapshot,
                estPromptTokens, estOutputTokens, tightestRemaining);
    }

    @Override
    public Attempt reserve(String model) {
        BigDecimal estCost = affordability.estCost(model, requirements, snapshot,
                estPromptTokens, estOutputTokens);
        boolean allowed = switch (ruleVerdict) {
            case ADMIT -> true;
            case REFUSE -> false;
            // UNSPOKEN: no cost rule resolved. With a healthy store that means no budget is
            // configured for this identity - admit. With the store DOWN it means the rules
            // could not speak at all: fail CLOSED through the durable ledger (B-8).
            case UNSPOKEN -> !storeErrored || failClosedAdmit(model, estCost);   // may THROW under deny
            // FENCED: the store answered that a gating balance cannot be believed. Admitting would
            // re-grant spend a lost counter had recorded, so this refuses under allow as well (D4).
            // Thrown, like budget_unverifiable, because the cap belongs to the identity: every arm
            // is equally fenced and hopping would burn the ladder to reach the same refusal.
            case FENCED -> {
                meters.counter("pointsman.budget.fenced_refusals").increment();
                throw new dev.pointsman.gateway.exception.BudgetRecoveringException(
                        "the counter's trust epoch is missing, stale, or from another generation");
            }
        };
        if (!allowed) {
            return DENIED;
        }
        // THE MODEL-KEYED RECHECK (group requests only - a Target's model rules reserved at
        // admission): reserve atomically against exactly the counters admission could not
        // resolve. A refusal here writes nothing and eliminates THIS ARM (the BudgetReserved
        // shape - the ladder advances, the arm is never penalized: capacity/policy, not
        // quality); a store error is no-verdict and fails OPEN, the rate side's own posture.
        LimitRuleEngine.Count modelCount = null;
        if (engine != null && !model.equals(admissionModel)) {
            modelCount = engine.attemptForModel(bundle, scopePath, model,
                    estPromptTokens + estOutputTokens, estCost, sessionId);
            if (modelCount.costVerdict() == RuleCostVerdict.FENCED) {
                // A model-keyed cap on an untrusted tag: the same identity-level refusal as admission's (D4).
                meters.counter("pointsman.budget.fenced_refusals").increment();
                throw new dev.pointsman.gateway.exception.BudgetRecoveringException(
                        "the counter's trust epoch is missing, stale, or from another generation");
            }
            if (!modelCount.storeErrored() && modelCount.wouldRefuse() != null) {
                tracing.eventCurrent("limit.model_rule_refused",
                        "pointsman.limits.constraint", modelCount.wouldRefuse(),
                        "pointsman.budget.model", model);
                meters.counter("pointsman.limits.model_rule_refusals",
                        "constraint", modelCount.wouldRefuse()).increment();
                return new ModelLimitedAttempt(
                        new ModelLimit(modelCount.wouldRefuse(), modelCount.retryAfterMillis()));
            }
            if (modelCount.storeErrored()) {
                if (!failClosedAdmit(model, estCost)) return DENIED;
                modelCount = null;   // no verdict, nothing reserved - nothing to reconcile
            }
        }
        // O-1 (G-B): an instantaneous decision → a span EVENT on the current span (the attempt span on
        // the sync path, the server span on streaming), never a new span. The NONE gate emits nothing,
        // so the Redis-off path stays event-silent by construction.
        tracing.eventCurrent("budget.reserved",
                "pointsman.budget.reserved_usd", estCost.toPlainString(),
                "pointsman.budget.model", model);
        return new LiveAttempt(model, modelCount);
    }

    /** A model-keyed rule refused this arm: pre-dispatch, nothing reserved, nothing to settle. */
    private static final class ModelLimitedAttempt implements Attempt {
        private final ModelLimit limit;

        private ModelLimitedAttempt(ModelLimit limit) {
            this.limit = limit;
        }

        @Override public boolean allowed() { return false; }
        @Override public ModelLimit modelLimit() { return limit; }
        @Override public void reconcile(long p, long c) { }
        @Override public void markServingDeferred() { }
        @Override public void release() { }
    }

    /**
     * The store is down: DENY requires atomic reservation; ALLOW may use a historical estimate.
     *
     * <h2>What the ledger can and cannot answer (September 2026 review, G10)</h2>
     * It answers for the credential, the principal, and the derived app and org scopes. An
     * authored deep scope, the platform ceiling and any model- or session-keyed cap come back
     * null: the usage table carries the identity chain and nothing else, so there is no query
     * behind them. Those caps used to be skipped and counted, and a request with NO answerable
     * cap left was admitted - which reads as "under budget" and means "nothing was checked".
     *
     * A readable ledger balance is historical evidence, not a reservation. In DENY mode every
     * applicable cap therefore requires the atomic counter store; concurrent requests cannot
     * spend the same remaining balance during an outage. Only explicitly uncapped traffic passes.
     */
    private boolean failClosedAdmit(String model, BigDecimal estCost) {
        meters.counter("pointsman_budget_failclosed_active").increment();
        if (oracle == null) {
            // Nothing can be proved at all. Under deny that is the 503's condition, not the 402's:
            // presenting "you are over your cap" would be the same lie this commit removes one
            // branch over. Under allow it stays a denial, which is what it has always been.
            log.warn("Budget UNENFORCED for model '{}' - the counter store is unavailable and there "
                    + "is no ledger oracle to fall back to (mode={}).", model, failureMode);
            if (failureMode == BudgetFailureMode.DENY) {
                meters.counter("pointsman.budget.unverifiable_refusals").increment();
                throw new dev.pointsman.gateway.exception.BudgetUnverifiableException(0);
            }
            return false;
        }
        BudgetOracle.Proof proof;
        try {
            proof = oracle.prove(bundle, scopePath, model, estCost);
        } catch (RuntimeException unavailable) {
            meters.counter("pointsman.budget.unverifiable_refusals").increment();
            throw new dev.pointsman.gateway.exception.BudgetUnverifiableException(0);
        }
        if (failureMode == BudgetFailureMode.DENY && proof.applicable() > 0 && proof.withinAnswerable()) {
            // Applicable caps the ledger cannot read. NOT a 402: the caller is not over budget,
            // the gateway cannot tell. Thrown rather than returned as a denial because a denial
            // eliminates the ARM and advances the ladder, and a spend cap belongs to the identity
            // - every arm is equally unprovable, so hopping would burn the ladder to reach the
            // same answer. Same throw site as the 402, so it propagates the same way.
            meters.counter("pointsman.budget.unverifiable_refusals").increment();
            log.warn("Budget UNVERIFIABLE for model '{}' - the counter store is unavailable and {} "
                    + "applicable cap(s) cannot be reserved atomically. Refusing (503) because "
                    + "pointsman.budget.failure-mode=deny.", model, proof.applicable());
            throw new dev.pointsman.gateway.exception.BudgetUnverifiableException(proof.applicable());
        }
        log.warn("Budget in FAIL-CLOSED mode for model '{}' — counter store unavailable, enforcing on "
                + "the ledger-oracle estimate only (no reconcile to actual). Spend is estimate-bounded "
                + "for this request. Caps the ledger could not read: {} (mode={}).",
                model, proof.unanswerable(), failureMode);
        return proof.withinAnswerable();
    }

    @Override
    public void reconcileServing(long promptTokens, long completionTokens) {
        Attempt s = serving.get();
        if (s != null) {
            s.reconcile(promptTokens, completionTokens);
        }
    }

    @Override
    public Optional<BigDecimal> remaining() {
        return tightestRemaining;
    }

    @Override
    public void reconcileServing(long promptTokens, long completionTokens, BigDecimal cost) {
        Attempt attempt = serving.get();
        if (attempt != null) attempt.reconcile(promptTokens, completionTokens, cost);
    }

    @Override
    public BigDecimal cheapestEstCost(List<String> models) {
        return models.stream()
                .map(m -> affordability.estCost(m, requirements, snapshot, estPromptTokens, estOutputTokens))
                .min(BigDecimal::compareTo)
                .orElse(BigDecimal.ZERO);
    }

    /** The real, non-conservative cost of {@code model} at the ACTUAL token counts (reconcile basis). */
    private BigDecimal actualCost(String model, long promptTokens, long completionTokens) {
        return snapshot != null && snapshot.isPriced(model)
                ? snapshot.cost(model, (int) promptTokens, (int) completionTokens)
                : BigDecimal.ZERO;
    }

    private static final Attempt DENIED = new Attempt() {
        @Override public boolean allowed() { return false; }
        @Override public void reconcile(long p, long c) { }
        @Override public void markServingDeferred() { }
        @Override public void release() { }
    };

    /** A live attempt whose money events fire exactly once (B-6 guard). The counters themselves
     *  reconcile at the request's exits on the rule side; this carries the per-attempt
     *  observability the column reservation used to. */
    private final class LiveAttempt implements Attempt {
        private final String model;
        /** The model-keyed rule reservation riding this attempt (null = none applied): its
         *  tokens/cost reconcile to the truth with the attempt, through the SAME per-counter
         *  reconcile every reservation uses; the request burn on an attempted arm stands. */
        private final LimitRuleEngine.Count modelCount;
        private volatile boolean settled;

        private LiveAttempt(String model, LimitRuleEngine.Count modelCount) {
            this.model = model;
            this.modelCount = modelCount;
        }

        @Override
        public boolean allowed() {
            return true;
        }

        @Override
        public synchronized void reconcile(long promptTokens, long completionTokens) {
            reconcile(promptTokens, completionTokens, actualCost(model, promptTokens, completionTokens));
        }

        @Override
        public synchronized void reconcile(long promptTokens, long completionTokens, BigDecimal actual) {
            if (settled) {
                return;   // B-6: already reconciled/released — never emit twice
            }
            settled = true;
            if ((promptTokens | completionTokens) == 0L) {
                // A failed/aborted attempt with no reported usage: count the unbilled failure —
                // never silently drop a cost we might owe (REQ-S4-04).
                meters.counter("gateway.budget.unbilled_attempt").increment();
            }
            if (modelCount != null) {
                modelCount.reconcile(promptTokens + completionTokens,
                        actual);
            }
            // O-1 (G-B), inside the settle-once guard so a double-call can never double-emit: a zero
            // actual is the failed-attempt refund (budget.released), anything else is the real charge.
            if (actual.signum() == 0) {
                tracing.eventCurrent("budget.released", "pointsman.budget.model", model);
            } else {
                tracing.eventCurrent("budget.reconciled",
                        "pointsman.budget.actual_usd", actual.toPlainString(),
                        "pointsman.budget.model", model);
            }
        }

        @Override
        public void markServingDeferred() {
            serving.set(this);   // the controller reconciles this at stream completion (B-3)
        }

        @Override
        public synchronized void release() {
            if (settled) {
                return;
            }
            settled = true;
            if (modelCount != null) {
                modelCount.reconcile(0L, BigDecimal.ZERO);   // never dispatched: estimates to zero
            }
            tracing.eventCurrent("budget.released", "pointsman.budget.model", model);   // O-1 (G-B)
        }
    }
}
