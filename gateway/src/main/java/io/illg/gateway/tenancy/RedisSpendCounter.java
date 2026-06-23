package io.illg.gateway.tenancy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.params.SetParams;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;

/**
 * A shared, near-real-time {@link SpendCounter} backed by Redis — fast <em>and</em> exact <em>and</em>
 * correct across instances, which the per-instance read-through cache could never be.
 *
 * <h2>How it stays exact</h2>
 * <ul>
 *   <li><b>One key per (dimension, value, window).</b> The key is {@code illg:spend:<scope.cacheKey()>},
 *       which embeds the window-start epoch — so a new budget period is a brand-new key that starts
 *       fresh. That, not any TTL, is what resets a budget.</li>
 *   <li><b>Live increments, not a stale cache.</b> {@link #record} does an atomic {@code INCRBYFLOAT}
 *       on every billable request, so a check reads spend that already includes in-flight traffic.
 *       There is no TTL-staleness window for over-budget requests to slip through.</li>
 *   <li><b>Cold keys seed from the ledger.</b> The first touch of a key (cold start, a Redis flush, or
 *       a window roll mid-period after spend already exists) seeds it from the exact {@code usage_events}
 *       total via {@code SET NX}, so the counter accounts for spend that predates this key. The
 *       seed-then-increment is a single Lua script, so concurrent cold writers can't lose an update or
 *       double-seed.</li>
 * </ul>
 *
 * <h2>Ordering contract</h2>
 * <p>{@link #record} <b>must run before</b> the usage row is saved. The cold-key seed reads the ledger
 * SUM; if the row were already persisted, the seed would include this event and the {@code INCRBYFLOAT}
 * would count it twice. {@code UsageRecorder} increments first, then saves.
 *
 * <h2>Fail-safe</h2>
 * <p>If Redis is unreachable, reads fall back to the exact ledger query (the same source the default
 * counter uses) and increments are dropped with a warning — never propagated. Budgets degrade to the
 * slower-but-exact path; they never break because Redis is down. A dropped increment self-heals: the
 * next cold seed re-reads the authoritative ledger total.
 *
 * <h2>Eviction</h2>
 * <p>A generous fixed TTL ({@code illg.budgets.redis.key-ttl-seconds}, default 40 days) is set when a
 * key is seeded. It only has to outlive the longest budget window (monthly) so an active key never
 * expires mid-window; its real job is to evict abandoned keys after a window rolls over.
 */
public class RedisSpendCounter implements SpendCounter {

    private static final Logger log = LoggerFactory.getLogger(RedisSpendCounter.class);

    /** Namespace so budget counters never collide with cache keys on a shared Redis. */
    static final String PREFIX = "illg:spend:";

    /**
     * Seed-if-absent, then increment — atomically. A fresh window key is initialised from the ledger
     * total ({@code ARGV[2]}) exactly once; every writer then adds its cost ({@code ARGV[1]}). Running
     * it as one script means two concurrent cold writers can neither lose an increment nor seed twice.
     */
    private static final String SEED_AND_INCR =
            "if redis.call('EXISTS', KEYS[1]) == 0 then "
          + "  redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3]) "
          + "end "
          + "return redis.call('INCRBYFLOAT', KEYS[1], ARGV[1])";

    private final UnifiedJedis jedis;
    /** Exact ledger reader — seeds cold keys and serves as the fail-safe when Redis is unreachable. */
    private final SpendCounter ledger;
    private final long keyTtlSeconds;

    public RedisSpendCounter(UnifiedJedis jedis, SpendCounter ledger, long keyTtlSeconds) {
        this.jedis = jedis;
        this.ledger = ledger;
        this.keyTtlSeconds = Math.max(1, keyTtlSeconds);
    }

    @Override
    public BigDecimal spent(SpendScope scope) {
        String key = key(scope);
        try {
            String value = jedis.get(key);
            if (value != null) {
                return new BigDecimal(value);
            }
            // Cold key: seed from the exact ledger total. SET NX so we never clobber a value a
            // concurrent writer has already established between our GET and our SET.
            BigDecimal seed = ledger.spent(scope);
            jedis.set(key, seed.toPlainString(), new SetParams().nx().ex(keyTtlSeconds));
            String after = jedis.get(key);
            return after != null ? new BigDecimal(after) : seed;
        } catch (JedisException e) {
            // Redis unavailable → fall back to the exact ledger read. Budgets must never break on Redis.
            log.warn("Redis spend read failed for {} ({}); falling back to the ledger", key, e.toString());
            return ledger.spent(scope);
        }
    }

    @Override
    public void record(Collection<SpendScope> scopes, BigDecimal cost) {
        if (cost == null || cost.signum() <= 0) {
            return;   // cache hits and zero-cost requests draw down no budget
        }
        String amount = cost.toPlainString();
        String ttl = Long.toString(keyTtlSeconds);
        for (SpendScope scope : scopes) {
            String key = key(scope);
            try {
                if (jedis.exists(key)) {
                    jedis.incrByFloat(key, cost.doubleValue());          // hot path: already seeded
                } else {
                    // Cold key: seed from the ledger then add this cost, atomically (no double-count,
                    // no lost update across concurrent cold writers).
                    BigDecimal seed = ledger.spent(scope);
                    jedis.eval(SEED_AND_INCR, List.of(key), List.of(amount, seed.toPlainString(), ttl));
                }
            } catch (RuntimeException e) {
                // Never break recording. A dropped increment self-heals at the next cold seed, which
                // re-reads the authoritative ledger total (which includes the row we're about to save).
                log.warn("Redis spend increment failed for {} ({}); ledger remains source of truth",
                        key, e.toString());
            }
        }
    }

    private static String key(SpendScope scope) {
        return PREFIX + scope.cacheKey();
    }
}
