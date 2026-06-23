package io.illg.gateway.tenancy;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * The default {@link SpendCounter}: reads the {@code usage_events} ledger directly on every check.
 *
 * <p>This is <b>exact</b> — there is no cache, so a budget can never overshoot because a stale value
 * said it was still under cap. The cost is one aggregate query per budget check (per request, per
 * budgeted candidate). That trade is deliberate: correctness over throughput for the single-instance /
 * default case.
 *
 * <p>The <em>performance</em> optimisation lives in the {@link RedisSpendCounter} behind this same
 * interface — a shared, near-real-time atomic counter (incremented per request, window-keyed) that is
 * fast <em>and</em> exact <em>and</em> correct across instances. A read-through cache is intentionally
 * <b>not</b> used here, because its staleness window admits over-budget traffic under load. The active
 * backend is chosen by {@code illg.budgets.counter-backend} in {@link BudgetCounterConfig}.
 */
public class LedgerSpendCounter implements SpendCounter {

    private final UsageEventRepository usageEvents;

    public LedgerSpendCounter(UsageEventRepository usageEvents) {
        this.usageEvents = usageEvents;
    }

    @Override
    public BigDecimal spent(SpendScope scope) {
        return switch (scope.dimension()) {
            case KEY      -> usageEvents.sumCostByVirtualKeyIdSince(UUID.fromString(scope.value()), scope.windowStart());
            case TENANT   -> usageEvents.sumCostByTenantIdSince(UUID.fromString(scope.value()), scope.windowStart());
            case MODEL    -> usageEvents.sumCostByModelSince(scope.value(), scope.windowStart());
            case INSTANCE -> usageEvents.sumCostSince(scope.windowStart());
        };
    }
}
