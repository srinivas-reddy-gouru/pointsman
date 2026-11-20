package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Fixed-window counter: a single key with the tumbling window bucket baked into the key name,
 * {@code INCRBY} + {@code EXPIRE} on the first hit. Cheapest strategy; its known weakness is the 2x
 * boundary burst, so it's the coarse safety-net option, not the default. {@code release} = {@code DECR}.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class FixedWindowStrategy implements RateLimitStrategy {

    public static final String NAME = "fixed-window";

    private final RedisScriptExecutor redis;
    private final java.time.Clock clock;
    private final RedisScript<Long> acquireScript;
    private final RedisScript<Long> releaseScript;
    private final RedisScript<Long> adjustScript;

    /** Test convenience — the system clock (behaviour-identical to the injected bean). */
    public FixedWindowStrategy(RedisScriptExecutor redis) {
        this(redis, java.time.Clock.systemUTC());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public FixedWindowStrategy(RedisScriptExecutor redis, java.time.Clock clock) {
        this.redis = redis;
        this.clock = clock;
        this.acquireScript = redis.longScript("lua/fixed_window_acquire.lua");
        this.releaseScript = redis.longScript("lua/fixed_window_release.lua");
        this.adjustScript = redis.longScript("lua/window_adjust.lua");
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Acquisition tryAcquire(CounterKey key, long cost, Limit limit) {
        long bucket = clock.millis() / limit.windowMillis();
        String bucketKey = windowKey(key, bucket);
        Long remaining = redis.evalLong(acquireScript, List.of(bucketKey),
                Long.toString(limit.count()), Long.toString(cost), Long.toString(limit.windowMillis()));
        // Release targets the acquire-time bucket key — the baked-in bucket id must match.
        return remaining != null && remaining >= 0
                ? Acquisition.acquired(List.of(bucketKey), cost, 0, remaining)
                : Acquisition.DENIED;
    }

    @Override
    public void release(Acquisition acquisition) {
        if (!acquisition.allowed()) {
            return;
        }
        redis.evalLong(releaseScript, acquisition.keys(), Long.toString(acquisition.cost()));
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
        // INCRBY the delta on the acquire-time bucket key (may be negative → effectively a DECR).
        redis.evalLong(adjustScript, acquisition.keys(), Long.toString(delta));
    }

    /** Single key with the window bucket baked into the name. */
    static String windowKey(CounterKey key, long bucket) {
        return "rl:fw:" + key.descriptor() + ":m" + bucket;
    }
}
