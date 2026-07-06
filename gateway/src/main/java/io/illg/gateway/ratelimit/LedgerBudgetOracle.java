package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.tenancy.UsageEventRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * The durable-ledger {@link BudgetOracle}: the fail-closed budget validator used when the Redis budget
 * counter is unavailable. It sums {@code usage_events} spend for each budget-limited scope in the bundle —
 * key → user → app → org, the <b>same scopes the Redis budget path enforces</b> — and admits only if every
 * one is under cap once the new cost is added. Being a {@code @Component}, it supersedes the interim
 * deny-all default ({@code RateLimitConfig}) via {@code @ConditionalOnMissingBean}: a Redis outage now
 * makes the correct under/over call against real spend, not a blanket denial.
 *
 * <h2>Window — current period only, never all-time</h2>
 * The sum is bounded to the <b>current tumbling budget window</b> ({@code floor(now / budgetWindowMillis) *
 * budgetWindowMillis} — the same bucket boundary the fixed-window Redis budget uses), so spend from a prior
 * period does not count. Summing all history would deny a tenant forever the instant they first hit their
 * monthly cap; only this period counts, and it resets each window exactly like the live path. This is the
 * same window-≠-all-time trap guarded on the Redis side, guarded here too.
 */
@Component
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "true")
public class LedgerBudgetOracle implements BudgetOracle {

    private final UsageEventRepository usageEvents;
    private final long budgetWindowMillis;

    public LedgerBudgetOracle(UsageEventRepository usageEvents, RateLimitProperties props) {
        this.usageEvents = usageEvents;
        this.budgetWindowMillis = props.getBudgetWindowMillis();
    }

    @Override
    public boolean withinBudget(IdentityBundle bundle, String model, BigDecimal additionalCost) {
        Instant since = currentWindowStart();
        BigDecimal cost = additionalCost != null ? additionalCost : BigDecimal.ZERO;

        // Check each budget-limited scope over the current window; deny if ANY would exceed its cap. A scope
        // with no budget cap (null) is skipped — and so is its query, so we never sum a scope we don't enforce.
        BigDecimal keyCap = bundle.keyLimits().budget();
        if (keyCap != null && bundle.keyId() != null
                && usageEvents.sumCostByApiKeyIdSince(bundle.keyId(), since).add(cost).compareTo(keyCap) > 0) {
            return false;
        }
        BigDecimal userCap = bundle.userLimits().budget();
        if (userCap != null && bundle.userId() != null
                && usageEvents.sumCostByUserIdSince(bundle.userId(), since).add(cost).compareTo(userCap) > 0) {
            return false;
        }
        BigDecimal appCap = bundle.appLimits().budget();
        if (appCap != null && bundle.appId() != null
                && usageEvents.sumCostByAppIdSince(bundle.appId(), since).add(cost).compareTo(appCap) > 0) {
            return false;
        }
        BigDecimal orgCap = bundle.orgLimits().budget();
        if (orgCap != null && bundle.orgId() != null
                && usageEvents.sumCostByOrgIdSince(bundle.orgId(), since).add(cost).compareTo(orgCap) > 0) {
            return false;
        }
        return true;   // every budget-limited scope is under cap for this window
    }

    /**
     * REQ-S4-01: the tightest remaining balance across the capped levels, for the affordability filter.
     * Same four scopes + same window boundary as {@link #withinBudget} — the durable-ledger read, which
     * lags the live Redis counter by the async reconcile (acceptable: the filter is best-effort, the
     * reserve is the gate). {@code empty} when no level is capped.
     */
    @Override
    public java.util.Optional<BigDecimal> tightestRemaining(IdentityBundle bundle) {
        Instant since = currentWindowStart();
        BigDecimal tightest = null;
        BigDecimal keyCap = bundle.keyLimits().budget();
        if (keyCap != null && bundle.keyId() != null) {
            tightest = min(tightest, keyCap.subtract(usageEvents.sumCostByApiKeyIdSince(bundle.keyId(), since)));
        }
        BigDecimal userCap = bundle.userLimits().budget();
        if (userCap != null && bundle.userId() != null) {
            tightest = min(tightest, userCap.subtract(usageEvents.sumCostByUserIdSince(bundle.userId(), since)));
        }
        BigDecimal appCap = bundle.appLimits().budget();
        if (appCap != null && bundle.appId() != null) {
            tightest = min(tightest, appCap.subtract(usageEvents.sumCostByAppIdSince(bundle.appId(), since)));
        }
        BigDecimal orgCap = bundle.orgLimits().budget();
        if (orgCap != null && bundle.orgId() != null) {
            tightest = min(tightest, orgCap.subtract(usageEvents.sumCostByOrgIdSince(bundle.orgId(), since)));
        }
        // Floor at zero: an over-cap level reads $0 remaining, never a negative that would let cost through.
        return tightest == null ? java.util.Optional.empty()
                : java.util.Optional.of(tightest.max(BigDecimal.ZERO));
    }

    private static BigDecimal min(BigDecimal current, BigDecimal candidate) {
        return current == null ? candidate : current.min(candidate);
    }

    /** Start of the current tumbling budget window — the same boundary the fixed-window Redis budget uses. */
    private Instant currentWindowStart() {
        long now = System.currentTimeMillis();
        return Instant.ofEpochMilli((now / budgetWindowMillis) * budgetWindowMillis);
    }
}
