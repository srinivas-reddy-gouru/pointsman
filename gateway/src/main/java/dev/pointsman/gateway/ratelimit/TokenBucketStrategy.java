package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Token bucket (the default strategy). {@code capacity = limit.count} (burst), {@code refill =
 * count/window} per ms. A single Redis hash key — cluster-safe with no hash tag. {@code tryAcquire}
 * refills and consumes in one atomic script; {@code release} is a capped refund (never a {@code DECR}).
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class TokenBucketStrategy implements RateLimitStrategy {

    public static final String NAME = "token-bucket";

    private final RedisScriptExecutor redis;
    private final java.time.Clock clock;
    private final RedisScript<Long> acquireScript;
    private final RedisScript<Long> releaseScript;
    private final RedisScript<Long> adjustScript;

    /** Test convenience — the system clock (behaviour-identical to the injected bean). */
    public TokenBucketStrategy(RedisScriptExecutor redis) {
        this(redis, java.time.Clock.systemUTC());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TokenBucketStrategy(RedisScriptExecutor redis, java.time.Clock clock) {
        this.redis = redis;
        this.clock = clock;
        this.acquireScript = redis.longScript("lua/token_bucket_acquire.lua");
        this.releaseScript = redis.longScript("lua/token_bucket_release.lua");
        this.adjustScript = redis.longScript("lua/token_bucket_adjust.lua");
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Acquisition tryAcquire(CounterKey key, long cost, Limit limit) {
        long capacity = limit.count();
        double refillPerMs = (double) limit.count() / limit.windowMillis();
        long ttlMs = Math.max(1, (long) Math.ceil(capacity / refillPerMs));   // refill-from-empty time
        long now = clock.millis();
        String bucketKey = bucketKey(key);
        Long remaining = redis.evalLong(acquireScript, List.of(bucketKey),
                Long.toString(capacity), Double.toString(refillPerMs), Long.toString(now),
                Long.toString(cost), Long.toString(ttlMs));
        return remaining != null && remaining >= 0
                ? Acquisition.acquired(List.of(bucketKey), cost, capacity, remaining)
                : Acquisition.DENIED;
    }

    @Override
    public void release(Acquisition acquisition) {
        if (!acquisition.allowed()) {
            return;   // denied acquire consumed nothing → nothing to refund
        }
        // Capped refund on the acquire-time key (never a DECR); Lua reads live tokens and no-ops if expired.
        redis.evalLong(releaseScript, acquisition.keys(),
                Long.toString(acquisition.capacity()), Long.toString(acquisition.cost()));
    }

    @Override
    public void adjust(Acquisition acquisition, long actualCost) {
        if (!acquisition.allowed()) {
            return;
        }
        long delta = actualCost - acquisition.cost();
        if (delta == 0) {
            return;
        }
        // Reconcile on the acquire-time key: consume the extra (delta>0) or capped-refund (delta<0).
        redis.evalLong(adjustScript, acquisition.keys(),
                Long.toString(acquisition.capacity()), Long.toString(delta));
    }

    /** Single key — cluster-safe, no hash tag needed. */
    static String bucketKey(CounterKey key) {
        return "rl:tb:" + key.descriptor();
    }
}
