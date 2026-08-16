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

    private final UsageEventRepository usageEvents;
    private final dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;
    private final java.time.Clock clock;

    public LedgerBudgetOracle(UsageEventRepository usageEvents,
                              dev.pointsman.gateway.core.store.LimitRuleRepository limitRules,
                              java.time.Clock clock) {
        this.usageEvents = usageEvents;
        this.limitRules = limitRules;
        this.clock = clock;
    }

    /** One level's cap + the start of ITS calendar period, from its rule row. Null = uncapped. */
    private record Cap(BigDecimal value, Instant since) { }

    private Cap capOf(String level, java.util.UUID rowId) {
        return limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, "budget", rowId))
                .map(e -> {
                    var rule = e.toDomain();
                    Instant since = rule.window().kind() == dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR
                            ? dev.pointsman.gateway.core.limit.CalendarBucket.of(rule.window(), clock.instant()).start()
                            : Instant.EPOCH;   // a rolling cost rule is not projected; conservative if ever seen
                    return new Cap(rule.budget(), since);
                })
                .orElse(null);
    }

    @Override
    public boolean withinBudget(IdentityBundle bundle, String model, BigDecimal additionalCost) {
        BigDecimal cost = additionalCost != null ? additionalCost : BigDecimal.ZERO;

        // Check each budget-ruled level over ITS OWN calendar period; deny if ANY would exceed.
        Cap keyCap = bundle.keyId() != null ? capOf("key", bundle.keyId()) : null;
        if (keyCap != null && usageEvents.sumCostByApiKeyIdSince(bundle.keyId(), keyCap.since())
                .add(cost).compareTo(keyCap.value()) > 0) {
            return false;
        }
        Cap userCap = bundle.userId() != null ? capOf("user", bundle.userId()) : null;
        if (userCap != null && usageEvents.sumCostByUserIdSince(bundle.userId(), userCap.since())
                .add(cost).compareTo(userCap.value()) > 0) {
            return false;
        }
        Cap appCap = bundle.appId() != null ? capOf("app", bundle.appId()) : null;
        if (appCap != null && usageEvents.sumCostByAppIdSince(bundle.appId(), appCap.since())
                .add(cost).compareTo(appCap.value()) > 0) {
            return false;
        }
        Cap orgCap = bundle.orgId() != null ? capOf("org", bundle.orgId()) : null;
        if (orgCap != null && usageEvents.sumCostByOrgIdSince(bundle.orgId(), orgCap.since())
                .add(cost).compareTo(orgCap.value()) > 0) {
            return false;
        }
        return true;   // every budget-ruled level is under cap for its period
    }

    /**
     * REQ-S4-01: the tightest remaining balance across the capped levels, for the affordability filter.
     * Same four scopes + same window boundary as {@link #withinBudget} — the durable-ledger read, which
     * lags the live Redis counter by the async reconcile (acceptable: the filter is best-effort, the
     * reserve is the gate). {@code empty} when no level is capped.
     */
    @Override
    public java.util.Optional<BigDecimal> tightestRemaining(IdentityBundle bundle) {
        BigDecimal tightest = null;
        Cap keyCap = bundle.keyId() != null ? capOf("key", bundle.keyId()) : null;
        if (keyCap != null) {
            tightest = min(tightest, keyCap.value()
                    .subtract(usageEvents.sumCostByApiKeyIdSince(bundle.keyId(), keyCap.since())));
        }
        Cap userCap = bundle.userId() != null ? capOf("user", bundle.userId()) : null;
        if (userCap != null) {
            tightest = min(tightest, userCap.value()
                    .subtract(usageEvents.sumCostByUserIdSince(bundle.userId(), userCap.since())));
        }
        Cap appCap = bundle.appId() != null ? capOf("app", bundle.appId()) : null;
        if (appCap != null) {
            tightest = min(tightest, appCap.value()
                    .subtract(usageEvents.sumCostByAppIdSince(bundle.appId(), appCap.since())));
        }
        Cap orgCap = bundle.orgId() != null ? capOf("org", bundle.orgId()) : null;
        if (orgCap != null) {
            tightest = min(tightest, orgCap.value()
                    .subtract(usageEvents.sumCostByOrgIdSince(bundle.orgId(), orgCap.since())));
        }
        // Floor at zero: an over-cap level reads $0 remaining, never a negative that would let cost through.
        return tightest == null ? java.util.Optional.empty()
                : java.util.Optional.of(tightest.max(BigDecimal.ZERO));
    }

    private static BigDecimal min(BigDecimal current, BigDecimal candidate) {
        return current == null ? candidate : current.min(candidate);
    }
}
