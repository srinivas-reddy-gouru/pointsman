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
    private final AtomicReference<Attempt> serving = new AtomicReference<>();

    public RequestBudgetGate(AffordabilityFilter affordability, MeterRegistry meters,
                             IdentityBundle bundle, Requirements requirements, RegistrySnapshot snapshot,
                             long estPromptTokens, long estOutputTokens,
                             Optional<BigDecimal> tightestRemaining,
                             dev.pointsman.gateway.observability.GatewayTracing tracing,
                             RuleCostVerdict ruleVerdict, boolean storeErrored, BudgetOracle oracle) {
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
            case UNSPOKEN -> !storeErrored || failClosedAdmit(model, estCost);
        };
        if (!allowed) {
            return DENIED;
        }
        // O-1 (G-B): an instantaneous decision → a span EVENT on the current span (the attempt span on
        // the sync path, the server span on streaming), never a new span. The NONE gate emits nothing,
        // so the Redis-off path stays event-silent by construction.
        tracing.eventCurrent("budget.reserved",
                "pointsman.budget.reserved_usd", estCost.toPlainString(),
                "pointsman.budget.model", model);
        return new LiveAttempt(model);
    }

    /** B-8: the store is down, so budget enforcement drops to estimate-only against the ledger. */
    private boolean failClosedAdmit(String model, BigDecimal estCost) {
        meters.counter("pointsman_budget_failclosed_active").increment();
        log.warn("Budget in FAIL-CLOSED mode for model '{}' — counter store unavailable, enforcing on "
                + "the ledger-oracle estimate only (no reconcile to actual). Spend is estimate-bounded "
                + "for this request.", model);
        return oracle != null && oracle.withinBudget(bundle, model, estCost);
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
        private volatile boolean settled;

        private LiveAttempt(String model) {
            this.model = model;
        }

        @Override
        public boolean allowed() {
            return true;
        }

        @Override
        public synchronized void reconcile(long promptTokens, long completionTokens) {
            if (settled) {
                return;   // B-6: already reconciled/released — never emit twice
            }
            settled = true;
            if ((promptTokens | completionTokens) == 0L) {
                // A failed/aborted attempt with no reported usage: count the unbilled failure —
                // never silently drop a cost we might owe (REQ-S4-04).
                meters.counter("gateway.budget.unbilled_attempt").increment();
            }
            BigDecimal actual = actualCost(model, promptTokens, completionTokens);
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
            tracing.eventCurrent("budget.released", "pointsman.budget.model", model);   // O-1 (G-B)
        }
    }
}
