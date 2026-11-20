package dev.pointsman.gateway.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wiring for the rate-limit subsystem (Redis-gated, like the strategies and dimensions it supports).
 */
@Configuration
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class RateLimitConfig {

    private static final Logger log = LoggerFactory.getLogger(RateLimitConfig.class);

    /**
     * Default {@link BudgetOracle} used only when the concrete {@code LedgerBudgetOracle} is absent
     * at the controller cutover, once {@code usage_events} carries org/app/user columns. It is
     * <b>fail-closed by construction</b>: with no way to validate the balance during a Redis outage, it
     * denies: the budget gate ({@link RequestBudgetGate}) must never let spend run unbounded on an unknown balance. Replaced
     * automatically ({@link ConditionalOnMissingBean}) when the real oracle is added.
     */
    @Bean
    @ConditionalOnMissingBean(BudgetOracle.class)
    BudgetOracle failClosedBudgetOracle() {
        log.info("No durable-ledger BudgetOracle configured — budget fails CLOSED (denies) during a Redis "
                + "outage until the ledger adapter binds at cutover");
        return (bundle, path, model, additionalCost) -> false;
    }
}
