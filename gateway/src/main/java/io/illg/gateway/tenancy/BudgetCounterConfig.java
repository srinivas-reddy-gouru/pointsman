package io.illg.gateway.tenancy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.UnifiedJedis;

/**
 * Selects the {@link SpendCounter} backend from {@code illg.budgets.counter-backend}, mirroring the
 * cache's backend switch so there's one consistent idiom:
 * <ul>
 *   <li>{@code ledger} (default) → {@link LedgerSpendCounter}: exact, queries the {@code usage_events}
 *       ledger on every check. No Redis; correct for a single instance and for the whole test suite.</li>
 *   <li>{@code redis} → {@link RedisSpendCounter}: a shared atomic counter — fast <em>and</em> exact
 *       <em>and</em> correct across instances. This is the answer to multi-instance budget accuracy.</li>
 * </ul>
 *
 * <p>The default counter used to carry {@code @Component}; centralising creation here makes the choice
 * mutually exclusive (exactly one {@link SpendCounter} bean), the same pattern as {@code CacheBackendConfig}.
 * The Redis backend owns a dedicated {@link JedisPooled} so budgets don't depend on whether the cache
 * also uses Redis; both simply point at {@code spring.data.redis.*}.
 */
@Configuration
public class BudgetCounterConfig {

    private static final Logger log = LoggerFactory.getLogger(BudgetCounterConfig.class);

    @Bean
    @ConditionalOnProperty(name = "illg.budgets.counter-backend", havingValue = "ledger", matchIfMissing = true)
    SpendCounter ledgerSpendCounter(UsageEventRepository usageEvents) {
        log.info("Budget counter backend: ledger-direct (illg.budgets.counter-backend=ledger) — exact, no cache");
        return new LedgerSpendCounter(usageEvents);
    }

    @Bean
    @ConditionalOnProperty(name = "illg.budgets.counter-backend", havingValue = "redis")
    SpendCounter redisSpendCounter(UnifiedJedis budgetJedis, UsageEventRepository usageEvents,
                                   @Value("${illg.budgets.redis.key-ttl-seconds:3456000}") long keyTtlSeconds) {
        log.info("Budget counter backend: Redis shared counter (illg.budgets.counter-backend=redis), key TTL {}s",
                keyTtlSeconds);
        // The ledger reader is the seed source for cold keys and the fail-safe when Redis is down.
        return new RedisSpendCounter(budgetJedis, new LedgerSpendCounter(usageEvents), keyTtlSeconds);
    }

    /**
     * Dedicated Jedis client for budget counters; separate lifecycle from the cache's client. Only
     * created when the Redis counter backend is selected.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "illg.budgets.counter-backend", havingValue = "redis")
    UnifiedJedis budgetJedis(@Value("${spring.data.redis.host:localhost}") String host,
                             @Value("${spring.data.redis.port:6379}") int port) {
        log.info("Budget Jedis client → {}:{}", host, port);
        return new JedisPooled(host, port);
    }
}
