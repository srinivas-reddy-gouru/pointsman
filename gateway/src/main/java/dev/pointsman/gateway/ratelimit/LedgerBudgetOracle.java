package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * The durable-ledger {@link BudgetOracle}: the fail-closed budget validator used when the counter
 * store is unavailable. RE-HOMED since the columns retired: each level's CAP now reads from its
 * RULE row (the only place a budget lives), and the spend sum is bounded to that rule's OWN
 * CALENDAR PERIOD ({@link dev.pointsman.gateway.core.limit.CalendarBucket} - what is spent this month
 * counts against a monthly cap, exactly as the live counters bucket it). Postgres serves both
 * the rules and the ledger, so a Redis outage changes the source of truth, not its shape.
 * key -> user -> app -> org, the same levels the rule engine enforces; a level with no budget
 * rule is skipped, query and all.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class LedgerBudgetOracle implements BudgetOracle {

    /** Cost caps this oracle resolved but the ledger cannot answer for - the residual of KI-6.
     *  Counted rather than silent: a cap that is skipped is a cap that is not enforced during an
     *  outage, and the previous version of that had no instrument at all. */
    static final String UNANSWERABLE = "pointsman.budget.oracle.unanswerable";

    private final UsageEventRepository usageEvents;
    private final dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;
    private final java.time.Clock clock;
    private final io.micrometer.core.instrument.Counter unanswerable;

    public LedgerBudgetOracle(UsageEventRepository usageEvents,
                              dev.pointsman.gateway.core.store.LimitRuleRepository limitRules,
                              java.time.Clock clock,
                              io.micrometer.core.instrument.MeterRegistry meters) {
        this.usageEvents = usageEvents;
        this.limitRules = limitRules;
        this.clock = clock;
        this.unanswerable = meters.counter(UNANSWERABLE);
    }

    /** One resolved cost cap: the ceiling, the start of ITS calendar period, and the ledger sum
     *  that answers for it. */
    private record Cap(BigDecimal value, Instant since, java.util.function.Supplier<BigDecimal> spent) { }

    /**
     * THE CAPS THIS REQUEST IS SUBJECT TO, resolved THE WAY THE ENGINE RESOLVES THEM.
     *
     * <p><b>This used to look rules up by a DERIVED id</b>
     * ({@code Derivation.limitRuleId(level, "budget", rowId)}), which only {@code CoreProjector}
     * writes - so a budget created through the rules API, which saves with a random id, was
     * invisible here and admitted without limit for the whole of a Redis outage. Both shapes
     * always enforced correctly in normal operation, because the engine resolves BY SCOPE, so
     * nothing in day-to-day behaviour hinted at the disagreement. KI-6.
     *
     * <p>The fix is not a second matching implementation: it walks the same path with the same
     * {@link LimitResolver} the engine uses, so a rule the engine would enforce is a rule this
     * finds, by construction rather than by two functions being kept in step.
     */
    private Caps costCaps(IdentityBundle bundle,
            dev.pointsman.gateway.core.scope.ScopePath enginePath, String model) {
        // THE PATH IS THE CALLER'S, never re-derived here. This read used to prefer
        // bundle.resolvedPath() - the credential's STORED path - while the engine walked the
        // flag-resolved one, so the two legs of budget enforcement could read different
        // tenancy models the moment a key was homed at an authored scope (the key-door
        // slice). In practice the divergence was bounded: a deep-scope cap is unanswerable
        // to the ledger and was skipped-and-counted, not enforced - but the unanswerable
        // counter ticked for a model the engine was not reading, and the contract in this
        // class's own javadoc ("resolved the way the engine resolves them") was broken by
        // construction. Now the controller hands both legs the same path; the derivation
        // below is only the null-fallback, mirroring resolveRequestPath's own degraded case.
        // Corrected 2026-09-01; pinned by theMirrorPathNeverShowsTheOracleADeepCounter.
        dev.pointsman.gateway.core.scope.ScopePath path = enginePath != null
                ? enginePath
                : dev.pointsman.gateway.core.shadow.ScopePathShadow
                        .derive(bundle.appId(), bundle.orgId()).path();

        java.util.List<java.util.UUID> scopeIds = path.fromTargetToRoot().stream()
                .map(dev.pointsman.gateway.core.scope.ScopeRef::id).toList();
        java.util.Map<java.util.UUID, java.util.List<dev.pointsman.gateway.core.limit.LimitRule>> byScope =
                new java.util.HashMap<>();
        for (var e : limitRules.findByScopeIdIn(scopeIds)) {
            var rule = e.toDomain();
            byScope.computeIfAbsent(rule.scopeId(), k -> new java.util.ArrayList<>()).add(rule);
        }

        java.util.Map<dev.pointsman.gateway.core.limit.LimitAttribute, String> attributes =
                new java.util.EnumMap<>(dev.pointsman.gateway.core.limit.LimitAttribute.class);
        if (bundle.keyId() != null) {
            attributes.put(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL,
                    bundle.keyId().toString());
        }
        if (bundle.userId() != null) {
            attributes.put(dev.pointsman.gateway.core.limit.LimitAttribute.PRINCIPAL,
                    bundle.userId().toString());
        }
        if (model != null) {
            attributes.put(dev.pointsman.gateway.core.limit.LimitAttribute.MODEL, model);
        }

        java.util.List<Cap> caps = new java.util.ArrayList<>(4);
        int skipped = 0;
        for (var counter : dev.pointsman.gateway.core.limit.LimitResolver.resolve(
                path, attributes, id -> byScope.getOrDefault(id, java.util.List.of()))) {
            if (counter.identity().amount() != dev.pointsman.gateway.core.limit.LimitAmount.COST) {
                continue;
            }
            var window = counter.identity().window();
            Instant since = window.kind() == dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR
                    ? dev.pointsman.gateway.core.limit.CalendarBucket.of(window, clock.instant()).start()
                    : Instant.EPOCH;   // a rolling cost rule is not projected; conservative if seen
            java.util.function.Supplier<BigDecimal> spent = spentFor(counter, bundle, since);
            if (spent == null) {
                // THE RESIDUAL GAP, and it is counted rather than silent: usage_events carries the
                // identity chain only, so a cost rule counting by an authored tree scope, the
                // platform ceiling, a model or a session has no ledger query behind it. Skipped
                // here exactly as before - narrowing that is a separate decision (KI-6), and it
                // wants a schema change rather than a lookup change.
                unanswerable.increment();
                skipped++;
                continue;
            }
            caps.add(new Cap(counter.budget(), since, spent));
        }
        return new Caps(caps, skipped);
    }

    /** The caps the ledger could read, and how many applied that it could not. */
    private record Caps(java.util.List<Cap> readable, int unanswerable) { }

    /** The ledger sum that answers for a counter, or null when the ledger cannot answer at all. */
    private java.util.function.Supplier<BigDecimal> spentFor(
            dev.pointsman.gateway.core.limit.LimitCounter counter, IdentityBundle bundle, Instant since) {
        var by = counter.identity().countByResolved();
        if (by.containsKey(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL)
                && bundle.keyId() != null) {
            return () -> usageEvents.sumCostByApiKeyIdSince(bundle.keyId(), since);
        }
        if (by.containsKey(dev.pointsman.gateway.core.limit.LimitAttribute.PRINCIPAL)
                && bundle.userId() != null) {
            return () -> usageEvents.sumCostByUserIdSince(bundle.userId(), since);
        }
        String scope = by.get(dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE);
        if (scope != null && bundle.appId() != null && scope.equals(
                dev.pointsman.gateway.core.store.Derivation.appScopeId(bundle.appId()).toString())) {
            return () -> usageEvents.sumCostByAppIdSince(bundle.appId(), since);
        }
        if (scope != null && bundle.orgId() != null && scope.equals(
                dev.pointsman.gateway.core.store.Derivation.orgScopeId(bundle.orgId()).toString())) {
            return () -> usageEvents.sumCostByOrgIdSince(bundle.orgId(), since);
        }
        return null;
    }

    @Override
    public boolean withinBudget(IdentityBundle bundle, dev.pointsman.gateway.core.scope.ScopePath path,
            String model, BigDecimal additionalCost) {
        // UNCHANGED by the September 2026 review, deliberately: this is the SOFT answer, and
        // LedgerBudgetOracleTest#theDeepPathShowsTheCapAndCountsItUnanswerable pins it.
        return prove(bundle, path, model, additionalCost).withinAnswerable();
    }

    @Override
    public Proof prove(IdentityBundle bundle, dev.pointsman.gateway.core.scope.ScopePath path,
            String model, BigDecimal additionalCost) {
        BigDecimal cost = additionalCost != null ? additionalCost : BigDecimal.ZERO;
        Caps caps = costCaps(bundle, path, model);
        // Deny if ANY resolved cap would be exceeded over its own calendar period.
        for (Cap cap : caps.readable()) {
            if (cap.spent().get().add(cost).compareTo(cap.value()) > 0) {
                return new Proof(false, caps.unanswerable(), caps.readable().size() + caps.unanswerable());
            }
        }
        // Every cap the ledger CAN answer for is under its ceiling. Whether that means the spend
        // is proved depends on how many applied that it could not answer - see Proof.
        return new Proof(true, caps.unanswerable(), caps.readable().size() + caps.unanswerable());
    }

    /**
     * REQ-S4-01: the tightest remaining balance across the capped levels, for the affordability filter.
     * Same four scopes + same window boundary as {@link #withinBudget} — the durable-ledger read, which
     * lags the live Redis counter by the async reconcile (acceptable: the filter is best-effort, the
     * reserve is the gate). {@code empty} when no level is capped.
     */
    @Override
    public java.util.Optional<BigDecimal> tightestRemaining(IdentityBundle bundle,
            dev.pointsman.gateway.core.scope.ScopePath path) {
        BigDecimal tightest = null;
        for (Cap cap : costCaps(bundle, path, null).readable()) {
            tightest = min(tightest, cap.value().subtract(cap.spent().get()));
        }
        // Floor at zero: an over-cap level reads $0 remaining, never a negative that would let cost through.
        return tightest == null ? java.util.Optional.empty()
                : java.util.Optional.of(tightest.max(BigDecimal.ZERO));
    }

    private static BigDecimal min(BigDecimal current, BigDecimal candidate) {
        return current == null ? candidate : current.min(candidate);
    }
}
