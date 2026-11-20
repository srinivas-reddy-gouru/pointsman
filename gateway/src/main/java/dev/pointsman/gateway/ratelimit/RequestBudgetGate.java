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
 * rules yield no verdict; rate limits fail open, but SPEND MUST NEVER RUN UNBOUNDED. Under
 * {@code failure-mode=deny} the gate refuses any request with an enforcing cost cap, without
 * reading the ledger; under {@code allow} it consults the ledger via {@link BudgetOracle}, bounded
 * gateway-wide. Both fire {@code pointsman_budget_failclosed_active} so the degraded posture is
 * operator-visible. See {@link #failClosedAdmit}.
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
    /** Enforcing cost caps admission resolved, or -1 when unknown ({@link LimitRuleEngine.Count#enforcingCostCaps}). */
    private final int enforcingCostCaps;
    /** Bounds concurrent ledger reads under {@code allow} while the store is errored - gateway-wide when admission
     *  passes its shared semaphore; the shorter constructors get a gate-local one. */
    private final java.util.concurrent.Semaphore ledgerFallback;
    public static final int DEFAULT_LEDGER_FALLBACK_READS = 4;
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
    /** gb1 (12 Nov 2026): what admission reserved on the SHARED cost caps for a group request, or null (no binding: a
     *  Target, no enforcing cap, or no ADMIT verdict). An arm whose estimate exceeds it is denied before dispatch, so a
     *  group can never send more than the shared cap was asked to hold. */
    private final BigDecimal groupPriceBound;
    static final String GROUP_ARM_OVER_RESERVATION = "pointsman.budget.group_arm_over_reservation";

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

    /** R9's outage posture without the resolved caps: applicability is UNKNOWN, so an errored store fails closed. */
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
        this(affordability, meters, bundle, requirements, snapshot, estPromptTokens, estOutputTokens,
                tightestRemaining, tracing, ruleVerdict, storeErrored, oracle, engine, scopePath,
                admissionModel, sessionId, failureMode, -1,
                new java.util.concurrent.Semaphore(DEFAULT_LEDGER_FALLBACK_READS));
    }

    /** The full shape: admission's resolved enforcing caps and the gateway-wide ledger fallback bound. */
    public RequestBudgetGate(AffordabilityFilter affordability, MeterRegistry meters,
                             IdentityBundle bundle, Requirements requirements, RegistrySnapshot snapshot,
                             long estPromptTokens, long estOutputTokens,
                             Optional<BigDecimal> tightestRemaining,
                             dev.pointsman.gateway.observability.GatewayTracing tracing,
                             RuleCostVerdict ruleVerdict, boolean storeErrored, BudgetOracle oracle,
                             LimitRuleEngine engine,
                             dev.pointsman.gateway.core.scope.ScopePath scopePath,
                             String admissionModel, String sessionId,
                             BudgetFailureMode failureMode, int enforcingCostCaps,
                             java.util.concurrent.Semaphore ledgerFallback) {
        this(affordability, meters, bundle, requirements, snapshot, estPromptTokens, estOutputTokens,
                tightestRemaining, tracing, ruleVerdict, storeErrored, oracle, engine, scopePath,
                admissionModel, sessionId, failureMode, enforcingCostCaps, ledgerFallback, null);
    }

    /** gb1: the full shape plus the group's shared-reservation bound (null = none). */
    public RequestBudgetGate(AffordabilityFilter affordability, MeterRegistry meters,
                             IdentityBundle bundle, Requirements requirements, RegistrySnapshot snapshot,
                             long estPromptTokens, long estOutputTokens,
                             Optional<BigDecimal> tightestRemaining,
                             dev.pointsman.gateway.observability.GatewayTracing tracing,
                             RuleCostVerdict ruleVerdict, boolean storeErrored, BudgetOracle oracle,
                             LimitRuleEngine engine,
                             dev.pointsman.gateway.core.scope.ScopePath scopePath,
                             String admissionModel, String sessionId,
                             BudgetFailureMode failureMode, int enforcingCostCaps,
                             java.util.concurrent.Semaphore ledgerFallback, BigDecimal groupPriceBound) {
        this.groupPriceBound = groupPriceBound;
        this.enforcingCostCaps = enforcingCostCaps;
        this.ledgerFallback = ledgerFallback == null
                ? new java.util.concurrent.Semaphore(DEFAULT_LEDGER_FALLBACK_READS) : ledgerFallback;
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
        if (groupPriceBound != null) {
            // gb1: the group's members within what admission reserved, cheapest first; reserve() enforces the same bound.
            return affordability.affordable(candidates, requirements, snapshot,
                    estPromptTokens, estOutputTokens, Optional.of(groupPriceBound));
        }
        return affordability.affordable(candidates, requirements, snapshot,
                estPromptTokens, estOutputTokens, tightestRemaining);
    }

    /** fast-refusal v6: the verdicts {@link #reserve} refuses on whatever the model. Thrown with reserve()'s own
     *  exceptions and meters (and the same unverifiable log line, naming the admission's model), never twice: the
     *  router stops at this throw. */
    @Override
    public void refuseIfDecided() {
        switch (ruleVerdict) {
            case FENCED -> {
                meters.counter("pointsman.budget.fenced_refusals").increment();
                throw new dev.pointsman.gateway.exception.BudgetRecoveringException(
                        "the counter's trust epoch is missing, stale, or from another generation");
            }
            case UNRECORDED -> {
                meters.counter("pointsman.budget.unrecorded_refusals").increment();
                throw new dev.pointsman.gateway.exception.AdmissionUnrecordedException(
                        "the durable record of the reservation could not be written; the gateway log names the cause");
            }
            case UNSPOKEN -> {
                if (storeErrored && enforcingCostCaps != 0 && failureMode == BudgetFailureMode.DENY) {
                    failClosedAdmit(admissionModel == null ? "(unresolved)" : admissionModel, BigDecimal.ZERO, enforcingCostCaps);
                }
            }
            default -> { }
        }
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
            case UNSPOKEN -> !storeErrored || failClosedAdmit(model, estCost, enforcingCostCaps);   // may THROW
            // FENCED: the store answered that a gating balance cannot be believed. Admitting would
            // re-grant spend a lost counter had recorded, so this refuses under allow as well (D4).
            // Thrown, like budget_unverifiable, because the cap belongs to the identity: every arm
            // is equally fenced and hopping would burn the ladder to reach the same refusal.
            case FENCED -> {
                meters.counter("pointsman.budget.fenced_refusals").increment();
                throw new dev.pointsman.gateway.exception.BudgetRecoveringException(
                        "the counter's trust epoch is missing, stale, or from another generation");
            }
            // UNRECORDED (slice S3): reserved in Redis, and the manifest could not record ADMITTED. Thrown here, in
            // reserve(), which the ladder calls before every provider dispatch (ModelRouter), so no dispatch follows.
            case UNRECORDED -> {
                meters.counter("pointsman.budget.unrecorded_refusals").increment();
                throw new dev.pointsman.gateway.exception.AdmissionUnrecordedException(
                        "the durable record of the reservation could not be written; the gateway log names the cause");
            }
        };
        if (!allowed) {
            return DENIED;
        }
        if (groupPriceBound != null && estCost.compareTo(groupPriceBound) > 0) {
            // gb1: this arm costs more than the shared caps hold for the request. Denied before dispatch (the ladder
            // advances; with no arm left the router answers the terminal 402 budget_exhausted with nothing sent).
            meters.counter(GROUP_ARM_OVER_RESERVATION).increment();
            tracing.eventCurrent("budget.group_arm_over_reservation",
                    "pointsman.budget.model", model,
                    "pointsman.budget.estimate_usd", estCost.toPlainString(),
                    "pointsman.budget.reserved_usd", groupPriceBound.toPlainString());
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
                if (!failClosedAdmit(model, estCost, modelCount.enforcingCostCaps())) return DENIED;
                modelCount = null;   // no verdict, nothing reserved - nothing to reconcile
            }
        }
        // O-1 (G-B): an instantaneous decision → a span EVENT on the current span (the attempt span on
        // the sync path, the server span on streaming), never a new span. The NONE gate emits nothing,
        // so the Redis-off path stays event-silent by construction.
        tracing.eventCurrent("budget.reserved",
                "pointsman.budget.reserved_usd", estCost.toPlainString(),
                "pointsman.budget.model", model);
        return new LiveAttempt(model, modelCount, estCost);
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
     * The store is down: no atomic reservation is possible.
     *
     * <h2>DENY never reads the ledger (review of the 15 September stores smoke)</h2>
     * A readable ledger balance is historical evidence, not a reservation, so under DENY it could never admit a capped
     * request: it only chose between a 402 and a 503. Reading it anyway turned a counter-store outage into a database
     * outage - a stalled soak gateway held every pooled connection in organisation and key spend sums while refusing.
     * The decision now rests on what the engine resolved from the in-memory rule snapshot before it touched the store
     * ({@code enforcingCaps}): any enforcing cost cap refuses {@code 503 budget_unverifiable}, unknown applicability
     * (-1) refuses, and only a request with no enforcing cap passes. A caller already over a readable cap therefore gets
     * the 503 during an outage, not the 402 - telling those apart is exactly the read that is gone. The refusal is
     * thrown rather than returned as a denial: a denial eliminates the ARM and advances the ladder, and a spend cap
     * belongs to the identity, so every arm would reach the same answer.
     *
     * <h2>ALLOW reads the ledger, bounded</h2>
     * ALLOW admits on the ledger estimate. The ledger answers for the credential, the principal, and the derived app and
     * org scopes; an authored deep scope, the platform ceiling and any model- or session-keyed cap cannot be read and are
     * counted unanswerable. Reads take a permit from the gateway-wide ledger fallback bound without waiting; when none is
     * free the request takes the same path as a failed read (503), so ALLOW cannot flood the database either.
     */
    private boolean failClosedAdmit(String model, BigDecimal estCost, int enforcingCaps) {
        meters.counter("pointsman_budget_failclosed_active").increment();
        if (enforcingCaps == 0) {
            return true;   // no enforcing spend cap applies to this request: nothing to verify, in either mode
        }
        if (failureMode == BudgetFailureMode.DENY) {
            meters.counter("pointsman.budget.unverifiable_refusals").increment();
            log.warn("Budget UNVERIFIABLE for model '{}' - the counter store is unavailable and {} applicable "
                    + "spend cap(s) cannot be reserved atomically. Refusing (503) without reading the ledger because "
                    + "pointsman.budget.failure-mode=deny.", model, enforcingCaps < 0 ? "an unknown number of" : enforcingCaps);
            throw new dev.pointsman.gateway.exception.BudgetUnverifiableException(Math.max(enforcingCaps, 0));
        }
        if (oracle == null) {
            log.warn("Budget UNENFORCED for model '{}' - the counter store is unavailable and there is no ledger "
                    + "oracle to fall back to (mode=allow).", model);
            return false;
        }
        if (!ledgerFallback.tryAcquire()) {
            meters.counter("pointsman.budget.ledger_fallback_saturated").increment();
            meters.counter("pointsman.budget.unverifiable_refusals").increment();
            throw new dev.pointsman.gateway.exception.BudgetUnverifiableException(Math.max(enforcingCaps, 0));
        }
        BudgetOracle.Proof proof;
        try {
            proof = oracle.prove(bundle, scopePath, model, estCost);
        } catch (RuntimeException unavailable) {
            meters.counter("pointsman.budget.unverifiable_refusals").increment();
            throw new dev.pointsman.gateway.exception.BudgetUnverifiableException(0);
        } finally {
            ledgerFallback.release();
        }
        log.warn("Budget in FAIL-CLOSED mode for model '{}' — counter store unavailable, enforcing on "
                + "the ledger-oracle estimate only (no reconcile to actual). Spend is estimate-bounded "
                + "for this request. Caps the ledger could not read: {} (mode=allow).",
                model, proof.unanswerable());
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
        /** What this attempt reserved (AO-R2): an untrusted booking of it never settles below this. */
        private final BigDecimal reservedCost;
        private volatile boolean settled;

        private LiveAttempt(String model, LimitRuleEngine.Count modelCount, BigDecimal reservedCost) {
            this.model = model;
            this.modelCount = modelCount;
            this.reservedCost = reservedCost;
        }

        @Override
        public BigDecimal reservedCost() {
            return reservedCost;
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
