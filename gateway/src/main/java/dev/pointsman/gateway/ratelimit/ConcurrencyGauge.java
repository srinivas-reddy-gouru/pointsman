package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Live concurrency (in-flight requests) per scope, as a Redis <b>sorted set</b> (member = requestId,
 * score = start time ms) — NOT {@code INCR}/{@code DECR}+TTL, which under-counts when a low-traffic
 * scope holds one long stream whose key expires mid-flight. {@link #admit} is one atomic Lua; release is
 * a {@code ZREM}.
 *
 * <h2>{@code max-duration-ms} — the load-bearing constant</h2>
 * The gauge evicts entries older than {@code max-duration-ms} as crashed-instance leaks (a request that
 * started but whose release never ran). This window <b>must be longer than the longest possible
 * request</b>, or a still-live long stream would be evicted and the gauge would under-count — the exact
 * bug the sorted set exists to prevent, reintroduced via a too-small constant. The default is
 * <b>600&nbsp;000 ms (10 min)</b>, deliberately {@code 2x} the gateway's {@code SSE_TIMEOUT_MS} of 5 min
 * (the hard cap on any streaming request in {@code ChatCompletionsController}): no live request can
 * outlive 5 min, so 10 min never evicts a live one, while a genuine leak is reclaimed within 10 min.
 * Raise this in lockstep if the SSE timeout is ever raised.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class ConcurrencyGauge {

    private final RedisScriptExecutor redis;
    private final long maxDurationMs;
    private final java.time.Clock clock;
    private final RedisScript<Long> admitScript;
    private final RedisScript<Long> releaseScript;

    /** Test convenience — the system clock (behaviour-identical to the injected bean). */
    public ConcurrencyGauge(RedisScriptExecutor redis,
                            @Value("${pointsman.ratelimit.concurrency.max-duration-ms:600000}") long maxDurationMs) {
        this(redis, maxDurationMs, java.time.Clock.systemUTC());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ConcurrencyGauge(RedisScriptExecutor redis,
                            @Value("${pointsman.ratelimit.concurrency.max-duration-ms:600000}") long maxDurationMs,
                            java.time.Clock clock) {
        this.redis = redis;
        this.maxDurationMs = maxDurationMs;
        this.clock = clock;
        this.admitScript = redis.longScript("lua/concurrency_admit.lua");
        this.releaseScript = redis.longScript("lua/concurrency_release.lua");
    }

    /** Atomically admit one in-flight slot for {@code scope} iff fewer than {@code limit} are live. */
    public boolean admit(String scope, long limit, String requestId) {
        long now = clock.millis();
        Long ok = redis.evalLong(admitScript, List.of(gaugeKey(scope)),
                Long.toString(now), Long.toString(maxDurationMs), Long.toString(limit), requestId);
        return ok != null && ok == 1L;
    }

    /** Release the in-flight slot for {@code requestId} (call in a finally / stream doFinally). */
    public void release(String scope, String requestId) {
        redis.evalLong(releaseScript, List.of(gaugeKey(scope)), requestId);
    }

    long maxDurationMs() {
        return maxDurationMs;
    }

    static String gaugeKey(String scope) {
        return "conc:" + scope;
    }
}
