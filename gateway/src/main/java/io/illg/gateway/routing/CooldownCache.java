package io.illg.gateway.routing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Short-term per-provider rate-limit cooldown — the complement to the Resilience4j circuit
 * breaker. The circuit breaker opens on sustained failure-rate pressure (minutes). This cache
 * handles the <em>immediate</em> aftermath of a single HTTP 429: stop sending to that provider
 * for {@code illg.routing.cooldown-seconds} (default 5), then let it back in automatically.
 *
 * <h2>Multi-instance design</h2>
 * <p>The primary store is Redis ({@code illg:cooldown:{providerName}}, TTL-based). Redis keys
 * are cheap and expire by themselves — no cleanup thread needed. With Redis, a 429 from any
 * gateway instance immediately pauses that provider across <em>all</em> instances, preventing
 * the thundering-herd where every replica independently hammers a rate-limited provider.
 *
 * <p>Redis is optional: when {@link StringRedisTemplate} is absent (test profile, Redis down)
 * the cache falls back to a local {@link ConcurrentHashMap} of {@link Instant} expiry marks.
 * In-memory state is instance-local and resets on restart, but it is always better than no
 * cooldown at all. Any Redis I/O error during normal operation also falls back to local state
 * with a WARN log — the gateway never fails a request because the cooldown store is
 * unavailable.
 *
 * <h2>Complementary to the circuit breaker</h2>
 * <ul>
 *   <li>Circuit breaker: opens after {@code failure-rate-threshold}% retryable faults over
 *       a sliding window; stays open for {@code wait-duration-in-open-state} (default 10 s).
 *       Protects against sustained degradation.</li>
 *   <li>CooldownCache: activates on the <em>first</em> 429 from a provider; expires after
 *       {@code cooldown-seconds} (default 5 s). Protects against rate-limit hammering.</li>
 * </ul>
 * Both signals are checked by {@link HealthFilter} before a strategy selects a candidate.
 */
@Service
public class CooldownCache {

    private static final Logger log = LoggerFactory.getLogger(CooldownCache.class);
    private static final String KEY_PREFIX = "illg:cooldown:";

    private final StringRedisTemplate redis;
    private final int cooldownSeconds;

    /** In-memory expiry map — used when Redis is absent or throws. */
    private final ConcurrentHashMap<String, Instant> localExpiry = new ConcurrentHashMap<>();

    public CooldownCache(Optional<StringRedisTemplate> redis,
                         @Value("${illg.routing.cooldown-seconds:5}") int cooldownSeconds) {
        this.redis          = redis.orElse(null);
        this.cooldownSeconds = cooldownSeconds;
    }

    /**
     * Marks {@code providerName} as rate-limited for the configured cooldown window.
     * Call this immediately after receiving an HTTP 429 from the provider.
     */
    public void cooldown(String providerName) {
        if (redis != null) {
            try {
                redis.opsForValue().set(
                        KEY_PREFIX + providerName, "1", Duration.ofSeconds(cooldownSeconds));
                log.info("[cooldown] {} → cooling for {}s (Redis)", providerName, cooldownSeconds);
                return;
            } catch (Exception ex) {
                log.warn("[cooldown] Redis write failed for '{}', falling back to local: {}",
                        providerName, ex.getMessage());
            }
        }
        localExpiry.put(providerName, Instant.now().plusSeconds(cooldownSeconds));
        log.info("[cooldown] {} → cooling for {}s (local)", providerName, cooldownSeconds);
    }

    /**
     * Returns {@code true} if {@code providerName} is currently cooling down after a 429.
     * A {@code false} answer means the provider is ready to receive traffic again.
     */
    /** Test seam: clears all LOCAL cooldowns (tests run Redis-off, so this is total there).
     *  Deterministic state reset between tests that deliberately trip 429 cooldowns. */
    public void clearAll() {
        localExpiry.clear();
    }

    public boolean isOnCooldown(String providerName) {
        if (redis != null) {
            try {
                return Boolean.TRUE.equals(redis.hasKey(KEY_PREFIX + providerName));
            } catch (Exception ex) {
                log.warn("[cooldown] Redis read failed for '{}', falling back to local: {}",
                        providerName, ex.getMessage());
            }
        }
        Instant expiry = localExpiry.get(providerName);
        if (expiry == null) {
            return false;
        }
        if (Instant.now().isAfter(expiry)) {
            localExpiry.remove(providerName);
            return false;
        }
        return true;
    }
}
