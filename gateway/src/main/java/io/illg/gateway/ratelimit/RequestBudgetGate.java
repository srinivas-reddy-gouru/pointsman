package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.registry.RegistrySnapshot;
import io.illg.gateway.routing.Requirements;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The request-scoped {@link BudgetGate} (REQ-S4-02): one per request, bound to the bundle + the
 * request's estimate + the pinned snapshot. Reserve is conservative (the filter's estimate, image
 * multiplier included — B-5); reconcile charges the REAL cost (raw snapshot price, no multiplier), so an
 * over-reserve refunds at reconcile. The tightest remaining balance is read ONCE at construction (a
 * best-effort point-in-time value; the reserve is the real gate).
 *
 * <p>Per-attempt correctness: each {@link Attempt} reconciles-or-releases <b>exactly once</b> (a guard,
 * B-6 — a double-reconcile can't drive the counter negative, composing with the Lua clamp). A failed
 * attempt that reports no usage reconciles to zero and counts on a drift metric (REQ-S4-04). A reserve
 * that fell through to the fail-closed ledger path emits the B-8 signal.
 */
public final class RequestBudgetGate implements BudgetGate {

    private static final Logger log = LoggerFactory.getLogger(RequestBudgetGate.class);

    private final BudgetDimension budget;
    private final AffordabilityFilter affordability;
    private final MeterRegistry meters;
    private final IdentityBundle bundle;
    private final Requirements requirements;
    private final RegistrySnapshot snapshot;
    private final String requestType;
    private final long estPromptTokens;
    private final long estOutputTokens;
    private final Optional<BigDecimal> tightestRemaining;
    private final io.illg.gateway.observability.GatewayTracing tracing;
    private final RuleCostVerdict ruleVerdict;
    private final AtomicReference<Attempt> serving = new AtomicReference<>();

    /** Unit-fixture convenience — tracing off, rule verdict unspoken (the column gate decides,
     *  exactly the pre-flip behaviour the router fixtures were written against). */
    public RequestBudgetGate(BudgetDimension budget, AffordabilityFilter affordability, MeterRegistry meters,
                             IdentityBundle bundle, Requirements requirements, RegistrySnapshot snapshot,
                             String requestType, long estPromptTokens, long estOutputTokens,
                             Optional<BigDecimal> tightestRemaining) {
        this(budget, affordability, meters, bundle, requirements, snapshot, requestType,
                estPromptTokens, estOutputTokens, tightestRemaining,
                io.illg.gateway.observability.GatewayTracing.disabled(), RuleCostVerdict.UNSPOKEN);
    }

    public RequestBudgetGate(BudgetDimension budget, AffordabilityFilter affordability, MeterRegistry meters,
                             IdentityBundle bundle, Requirements requirements, RegistrySnapshot snapshot,
                             String requestType, long estPromptTokens, long estOutputTokens,
                             Optional<BigDecimal> tightestRemaining,
                             io.illg.gateway.observability.GatewayTracing tracing,
                             RuleCostVerdict ruleVerdict) {
        this.budget = budget;
        this.affordability = affordability;
        this.meters = meters;
        this.bundle = bundle;
        this.requirements = requirements;
        this.snapshot = snapshot;
        this.requestType = requestType;
        this.estPromptTokens = estPromptTokens;
        this.estOutputTokens = estOutputTokens;
        this.tightestRemaining = tightestRemaining == null ? Optional.empty() : tightestRemaining;
        this.tracing = tracing == null ? io.illg.gateway.observability.GatewayTracing.disabled() : tracing;
        this.ruleVerdict = ruleVerdict == null ? RuleCostVerdict.UNSPOKEN : ruleVerdict;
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
        BudgetReservation reservation = budget.reserve(bundle, model, requestType, estCost);
        if (reservation.validatedViaLedger()) {
            // B-8: fail-closed budget mode — enforcement is estimate-only against the ledger oracle.
            meters.counter("illg_budget_failclosed_active").increment();
            log.warn("Budget in FAIL-CLOSED mode for model '{}' — Redis counter unavailable, enforcing on "
                    + "the ledger-oracle estimate only (no reconcile to actual). Spend is estimate-bounded "
                    + "for this request.", model);
        }
        // THE FLIP: where the rules spoke, their verdict decides; the column reservation above
        // still computes and is compared (deleted next). UNSPOKEN - no cost rule resolved, e.g.
        // the config-derived default-key budget - keeps the column verdict: absence is
        // non-comparability, not disagreement.
        boolean columnAllowed = reservation.allowed();
        boolean allowed = switch (ruleVerdict) {
            case UNSPOKEN -> columnAllowed;
            case ADMIT -> true;
            case REFUSE -> false;
        };
        if (ruleVerdict != RuleCostVerdict.UNSPOKEN && columnAllowed != allowed) {
            meters.counter("illg.limits.decide.disagreement",
                    "direction", allowed ? "column_refused_rule_admitted" : "rule_refused_column_admitted",
                    "slot", "budget:" + model).increment();
            log.warn("[limits-decide] DISAGREEMENT at budget (model {}): rule verdict {} vs column "
                    + "{} - the rules' verdict stood", model, ruleVerdict,
                    columnAllowed ? "admitted" : "refused");
        }
        if (!allowed) {
            if (columnAllowed) {
                reservation.reconcile(BigDecimal.ZERO);   // refund the overruled column reserve
            }
            return DENIED;
        }
        if (!columnAllowed) {
            // the rules admit what the column refused: proceed, billing nothing column-side (the
            // denied column reserve held nothing) - the counting comparison records the divergence
            reservation = BudgetReservation.noOp();
        }
        // O-1 (G-B): an instantaneous decision → a span EVENT on the current span (the attempt span on
        // the sync path, the server span on streaming), never a new span. The NONE gate emits nothing,
        // so the Redis-off path stays event-silent by construction.
        tracing.eventCurrent("budget.reserved",
                "illg.budget.reserved_usd", estCost.toPlainString(),
                "illg.budget.model", model);
        return new LiveAttempt(model, reservation);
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

    /** A live reservation whose reconcile/release fire exactly once (B-6 guard). */
    private final class LiveAttempt implements Attempt {
        private final String model;
        private final BudgetReservation reservation;
        private volatile boolean settled;

        private LiveAttempt(String model, BudgetReservation reservation) {
            this.model = model;
            this.reservation = reservation;
        }

        @Override
        public boolean allowed() {
            return true;
        }

        @Override
        public synchronized void reconcile(long promptTokens, long completionTokens) {
            if (settled) {
                return;   // B-6: already reconciled/released — never adjust twice
            }
            settled = true;
            if ((promptTokens | completionTokens) == 0L) {
                // A failed/aborted attempt with no reported usage: refund the estimate (charge zero)
                // and count the unbilled failure — never silently drop a cost we might owe (REQ-S4-04).
                meters.counter("gateway.budget.unbilled_attempt").increment();
            }
            BigDecimal actual = actualCost(model, promptTokens, completionTokens);
            reservation.reconcile(actual);
            // O-1 (G-B), inside the settle-once guard so a double-call can never double-emit: a zero
            // actual is the failed-attempt refund (budget.released), anything else is the real charge.
            if (actual.signum() == 0) {
                tracing.eventCurrent("budget.released", "illg.budget.model", model);
            } else {
                tracing.eventCurrent("budget.reconciled",
                        "illg.budget.actual_usd", actual.toPlainString(),
                        "illg.budget.model", model);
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
            reservation.reconcile(BigDecimal.ZERO);   // never dispatched → refund the whole estimate
            tracing.eventCurrent("budget.released", "illg.budget.model", model);   // O-1 (G-B)
        }
    }
}
