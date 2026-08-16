package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Sliding-window counter: a weighted blend of the current and previous fixed windows
 * ({@code prev*(1-elapsed)+cur}) for smooth "N per window" semantics without the fixed window's boundary
 * burst. Two keys (current + previous window) <b>hash-tagged by the high-cardinality scope id</b> so they
 * co-locate on one Cluster slot. {@code release} = {@code DECR} the current-window counter.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class SlidingWindowStrategy implements RateLimitStrategy {

    public static final String NAME = "sliding-window";

    private final RedisScriptExecutor redis;
    private final java.time.Clock clock;
    private final RedisScript<Long> acquireScript;
    private final RedisScript<Long> releaseScript;
    private final RedisScript<Long> adjustScript;

    /** Test convenience — the system clock (behaviour-identical to the injected bean). */
    public SlidingWindowStrategy(RedisScriptExecutor redis) {
        this(redis, java.time.Clock.systemUTC());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SlidingWindowStrategy(RedisScriptExecutor redis, java.time.Clock clock) {
        this.redis = redis;
        this.clock = clock;
        this.acquireScript = redis.longScript("lua/sliding_window_acquire.lua");
        this.releaseScript = redis.longScript("lua/sliding_window_release.lua");
        this.adjustScript = redis.longScript("lua/window_adjust.lua");
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Acquisition tryAcquire(CounterKey key, long cost, Limit limit) {
        long now = clock.millis();
        long window = limit.windowMillis();
        long win = now / window;
        double elapsedFraction = (double) (now % window) / window;
        long ttl = 2 * window;   // the previous window must survive into the current one
        String currentKey = windowKey(key, win);
        Long remaining = redis.evalLong(acquireScript,
                List.of(currentKey, windowKey(key, win - 1)),
                Long.toString(limit.count()), Long.toString(cost),
                Double.toString(elapsedFraction), Long.toString(ttl));
        // Release targets the acquire-time current-window key — NOT one recomputed from a later now.
        return remaining != null && remaining >= 0
                ? Acquisition.acquired(List.of(currentKey), cost, 0, remaining)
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
        // INCRBY the delta on the acquire-time window key (may be negative → effectively a DECR).
        redis.evalLong(adjustScript, acquisition.keys(), Long.toString(delta));
    }

    /**
     * Hash-tagged by the scope id ({@code {sw:<scope>}...}) so the current + previous window keys share a
     * Cluster slot. The tag holds the high-cardinality scope id (never a low-cardinality value, which
     * would create a hot slot).
     */
    static String windowKey(CounterKey key, long window) {
        return "{sw:" + key.scope() + "}:" + key.model() + ":" + key.requestType() + ":" + window;
    }
}
