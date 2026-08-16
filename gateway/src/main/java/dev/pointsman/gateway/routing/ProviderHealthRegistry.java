package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.config.RoutingProperties.ProviderRateLimit;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory, per-provider outbound TPM/RPM tracker with a 60-second sliding window.
 *
 * <p>Records the number of tokens and requests sent to each upstream provider and exposes two signals:
 * <ul>
 *   <li>{@link #isAvailable} — {@code false} when the provider has used ≥90% of its configured
 *       TPM or RPM limit, used by the {@link dev.pointsman.gateway.routing.RouteFilter} chain and
 *       {@code RateLimitAwareStrategy} to avoid directing more traffic at a saturated provider.</li>
 *   <li>{@link #getCurrentTpm} / {@link #getCurrentRpm} — raw counters used by
 *       {@link dev.pointsman.gateway.routing.strategy.RateLimitAwareStrategy} to rank candidates.</li>
 * </ul>
 *
 * <h2>Sliding window</h2>
 * <p>Time is bucketed at 1-second granularity. Each {@link #recordOutbound} call atomically increments
 * the counter for the current epoch-second. {@link #getCurrentTpm} sums the last 60 buckets. The
 * window is therefore a floor-aligned 60-second count, not a precise rolling window — accurate enough
 * for admission control at the rates LLM providers impose.
 *
 * <h2>v0.1 scope</h2>
 * <p>This is single-instance only — counts reset on restart and are not shared across replicas.
 * A Redis-backed implementation (INCR + EXPIRE) is the v0.2 upgrade when the gateway runs
 * as multiple instances.
 */
@Component
public class ProviderHealthRegistry {

    private static final int  WINDOW_SECONDS     = 60;
    private static final double CAPACITY_THRESHOLD = 0.90;

    private final Map<String, ProviderRateLimit> limits;

    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, AtomicLong>> tokenBuckets =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, AtomicLong>> requestBuckets =
            new ConcurrentHashMap<>();

    public ProviderHealthRegistry(RoutingProperties props) {
        this.limits = props.providerLimits();
    }

    /**
     * Records that {@code promptTokens + completionTokens} tokens were sent to / received from
     * {@code providerName}. Called by {@link ModelRouter} after every successful provider response.
     */
    public void recordOutbound(String providerName, int promptTokens, int completionTokens) {
        long bucket = epochSecond();
        bucketsFor(tokenBuckets, providerName)
                .computeIfAbsent(bucket, k -> new AtomicLong())
                .addAndGet(promptTokens + completionTokens);
        bucketsFor(requestBuckets, providerName)
                .computeIfAbsent(bucket, k -> new AtomicLong())
                .incrementAndGet();
    }

    /**
     * Current tokens-per-minute for {@code providerName}: sum of tokens recorded in the last 60 seconds.
     * {@code 0} if no outbound calls have been recorded.
     */
    public long getCurrentTpm(String providerName) {
        return sumWindow(bucketsFor(tokenBuckets, providerName));
    }

    /**
     * Current requests-per-minute for {@code providerName}: sum of requests in the last 60 seconds.
     */
    public long getCurrentRpm(String providerName) {
        return sumWindow(bucketsFor(requestBuckets, providerName));
    }

    /**
     * Returns {@code true} if the provider has capacity for {@code estimatedTokens} more tokens in
     * this window. Returns {@code true} when no limits are configured for the provider (safe default).
     */
    public boolean isAvailable(String providerName, int estimatedTokens) {
        ProviderRateLimit limit = limits.get(providerName);
        if (limit == null) {
            return true;   // no limit configured → always available
        }
        if (limit.tpm() > 0) {
            long headroom = (long) (limit.tpm() * CAPACITY_THRESHOLD) - getCurrentTpm(providerName);
            if (headroom < estimatedTokens) {
                return false;
            }
        }
        if (limit.rpm() > 0) {
            long headroom = (long) (limit.rpm() * CAPACITY_THRESHOLD) - getCurrentRpm(providerName);
            if (headroom < 1) {
                return false;
            }
        }
        return true;
    }

    // ── Internal ─────────────────────────────────────────────────────────────────

    private long sumWindow(ConcurrentHashMap<Long, AtomicLong> buckets) {
        long cutoff = epochSecond() - WINDOW_SECONDS;
        return buckets.entrySet().stream()
                .filter(e -> e.getKey() > cutoff)
                .mapToLong(e -> e.getValue().get())
                .sum();
    }

    private static ConcurrentHashMap<Long, AtomicLong> bucketsFor(
            ConcurrentHashMap<String, ConcurrentHashMap<Long, AtomicLong>> outer,
            String providerName) {
        return outer.computeIfAbsent(providerName, k -> new ConcurrentHashMap<>());
    }

    private static long epochSecond() {
        return System.currentTimeMillis() / 1000;
    }
}
