package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.function.Function;

/**
 * Spend budget — TPM's estimate-before / reconcile-after <b>plus fail-closed</b>. Cost is money, carried
 * through the long-based counters as <b>micros</b> (millionths of a currency unit). Budget is cumulative
 * spend over a reset window, so it uses the <b>fixed-window</b> strategy (not the rate default).
 *
 * <p><b>Fails CLOSED.</b> Unlike RPM/TPM/concurrency (which fail open), a Redis outage on the budget
 * counter does not admit blindly — it validates against the durable ledger via {@link BudgetOracle} and
 * admits only if that says the scope is still under cap. If neither Redis nor the ledger is available, the
 * oracle returns {@code false} and the request is denied. Spend must never run unbounded.
 *
 * <h2>One counter per scope — no model/request-type partition</h2>
 * RPM/TPM counters deliberately partition by {@code (scope, model, request_type)} (cost isolation between
 * a cheap embeddings flood and the chat path). Budget must NOT: a cap is <b>cumulative spend for the
 * scope per reset window</b>, so all of a scope's spend lands on ONE counter ({@link #SCOPE_TOTAL} in the
 * model/type slots). Partitioned budget counters would multiply the effective cap by models × types and
 * disagree with {@link BudgetOracle} (which sums the scope's total ledger spend). This is the mirror of
 * the RPM/TPM metric-namespacing bug: there two metrics wrongly <em>shared</em> a key; here one budget
 * wrongly <em>fragmented</em> across keys. Counter-key partitioning is where correctness lives.
 */
@Component
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "true")
public class BudgetDimension {

    private static final Logger log = LoggerFactory.getLogger(BudgetDimension.class);
    private static final BigDecimal MICROS = new BigDecimal(1_000_000);

    /** One total counter per scope — the keying every dimension now shares. References the ONE
     *  statement of the slot value rather than restating it. */
    static final String SCOPE_TOTAL = CounterKey.UNQUALIFIED;

    /** A level's budget cap as micros, or null if unset. */
    static final Function<Limits, Long> BUDGET_MICROS =
            l -> l.budget() == null ? null : toMicros(l.budget());

    private final RateLimiter limiter;
    private final RateLimitStrategyRegistry strategies;
    private final RateLimitProperties props;
    private final BudgetOracle oracle;

    public BudgetDimension(RateLimiter limiter, RateLimitStrategyRegistry strategies,
                           RateLimitProperties props, BudgetOracle oracle) {
        this.limiter = limiter;
        this.strategies = strategies;
        this.props = props;
        this.oracle = oracle;
    }

    /** {@code model} feeds only the ledger oracle on the fail-closed path; neither it nor
     *  {@code requestType} partitions the budget counter (see class javadoc). */
    public BudgetReservation reserve(IdentityBundle bundle, String model, String requestType,
                                     BigDecimal estimatedCost) {
        List<ScopeRule> scopes = limiter.scopesFor(bundle, "budget",
                BUDGET_MICROS, props.getGlobalBudgetMicros(), props.getBudgetWindowMillis(),
                strategies.get(FixedWindowStrategy.NAME));   // cumulative spend → fixed window
        try {
            return BudgetReservation.viaRedis(limiter, limiter.acquireReserving(scopes, toMicros(estimatedCost)));
        } catch (RateLimitStoreException storeDown) {
            // Fail CLOSED: the Redis budget counter is unavailable → validate against the durable ledger.
            log.warn("Budget store unavailable — failing CLOSED via ledger oracle: {}", storeDown.toString());
            boolean under = oracle.withinBudget(bundle, model, estimatedCost);
            return BudgetReservation.viaLedger(under);
        }
    }

    /** Money → micros (millionths), rounded to the nearest micro. */
    static long toMicros(BigDecimal cost) {
        return cost.multiply(MICROS).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }
}
