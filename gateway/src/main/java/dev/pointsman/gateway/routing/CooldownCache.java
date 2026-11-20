package dev.pointsman.gateway.routing;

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
 * Short-term per-<b>deployment</b> rate-limit cooldown — the complement to the Resilience4j circuit
 * breaker. The circuit breaker opens on sustained failure-rate pressure (minutes) and stays
 * per-<em>provider</em> (the 429→cooldown / 5xx→breaker split). This cache handles the
 * <em>immediate</em> aftermath of a single HTTP 429: stop sending to that ONE deployment
 * ({@code provider:model}) for {@code pointsman.routing.cooldown-seconds} (default 5), then let it back in
 * automatically.
 *
 * <h2>Deployment granularity (REQ-S7-03)</h2>
 * <p>The key is the <b>deployment id</b> ({@code provider:model}), not the bare provider — a 429 on
 * {@code openai:gpt-4o} cools only that model, never its sibling {@code openai:gpt-4o-mini}. Cooling a
 * whole provider on one model's 429 would make the S9 ladder's sibling rungs unwalkable.
 *
 * <h2>Multi-instance design</h2>
 * <p>The primary store is Redis ({@code illg:cooldown:<key>}, TTL-based, where the key is the
 * deployment {@code provider:model} - or, for a provider that expresses credentials, the member
 * {@code provider:model@member-id} that {@link ProviderCredentialPool#cooldownKey} derives, so
 * one key's 429 cools that key alone). Redis keys
 * are cheap and expire by themselves — no cleanup thread needed. With Redis, a 429 from any
 * gateway instance immediately pauses that deployment across <em>all</em> instances, preventing
 * the thundering-herd where every replica independently hammers a rate-limited deployment.
 *
 * <p>Redis is optional: when the counter store is absent (test profile, Redis down)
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
    /** Package-private, not private, so {@code CooldownCacheTest} can PIN the literal: this
     *  is a Redis key prefix rather than an identifier, and a brand sweep that rewrote it
     *  would orphan live cooldown state as a side effect rather than a decision. */
    static final String KEY_PREFIX = "illg:cooldown:";

    private static final long DEFAULT_JITTER_MS = 2_000;

    private final StringRedisTemplate redis;
    /** Shared with every other counter-store consumer: the breaker is about the STORE's
     *  health, not about one caller's luck with it. */
    private final dev.pointsman.gateway.redis.RedisBreaker breaker;
    /** The shipped ceiling on an honoured Retry-After: five minutes. OpenAI's own reset headers
     *  say things like {@code 6m0s}; past that a key is effectively down for the window and a
     *  probe every five minutes costs one request. */
    static final long DEFAULT_MAX_SECONDS = 300;
    private final int cooldownSeconds;
    /** The longest wait a provider's own Retry-After is honoured for; above it the ceiling
     *  applies and the log says so. A provider asking for six hours is not getting six hours. */
    private final long cooldownMaxSeconds;
    private final long cooldownJitterMs;   // NEW-2 (b): spread the local-fallback re-probe window
    private final java.time.Clock clock;

    /** In-memory expiry map — used when Redis is absent or throws. */
    private final ConcurrentHashMap<String, Instant> localExpiry = new ConcurrentHashMap<>();

    /** Test convenience — the system clock + default jitter (behaviour-identical to the injected bean). */
    public CooldownCache(Optional<StringRedisTemplate> redis,
                         @Value("${pointsman.routing.cooldown-seconds:5}") int cooldownSeconds) {
        this(redis, cooldownSeconds, DEFAULT_JITTER_MS, java.time.Clock.systemUTC());
    }

    /** Test convenience — explicit clock, default jitter (keeps existing 3-arg constructions working). */
    public CooldownCache(Optional<StringRedisTemplate> redis, int cooldownSeconds, java.time.Clock clock) {
        this(redis, cooldownSeconds, DEFAULT_JITTER_MS, clock);
    }

    /** Test seam: an explicit template, so a test can hand several replicas one Redis - or one
     *  deliberately dead one, which is how the jitter's herd-spreading is proved. */
    public CooldownCache(Optional<StringRedisTemplate> redis, int cooldownSeconds,
                         long cooldownJitterMs, java.time.Clock clock) {
        this(redis, cooldownSeconds, cooldownJitterMs, clock,
                new dev.pointsman.gateway.redis.RedisBreaker());
    }

    /** Test seam with an explicit breaker, for tests that are about the circuit. */
    public CooldownCache(Optional<StringRedisTemplate> redis, int cooldownSeconds,
                         long cooldownJitterMs, java.time.Clock clock,
                         dev.pointsman.gateway.redis.RedisBreaker breaker) {
        this(redis, cooldownSeconds, DEFAULT_MAX_SECONDS, cooldownJitterMs, clock, breaker);
    }

    /** Test seam with an explicit ceiling, for tests that are about honouring Retry-After. */
    public CooldownCache(Optional<StringRedisTemplate> redis, int cooldownSeconds,
                         long cooldownMaxSeconds, long cooldownJitterMs, java.time.Clock clock,
                         dev.pointsman.gateway.redis.RedisBreaker breaker) {
        this.breaker           = breaker;
        this.redis             = redis.orElse(null);
        this.cooldownSeconds   = cooldownSeconds;
        this.cooldownMaxSeconds = cooldownMaxSeconds;
        this.cooldownJitterMs  = cooldownJitterMs;
        this.clock             = clock;
    }

    /**
     * THE WIRED CONSTRUCTOR, taking the connection FACTORY rather than a template.
     *
     * <p>This class asked Spring for {@code Optional<StringRedisTemplate>} from the day it was
     * written, and there is no {@code StringRedisTemplate} bean in this application - RedisConfig
     * says so in its own javadoc: consumers inject the factory they need by qualifier and build
     * their own operations on top. So the Optional resolved to EMPTY in every real context, the
     * Redis branch below never ran here, and every instance has been keeping private cooldowns.
     *
     * <p><b>Nothing looked wrong, which is why it lasted.</b> The local fallback is deliberate and
     * jittered, so the behaviour was degraded rather than broken: cooldowns worked, they just did
     * not cross instances. What was false was the claim in this class's own javadoc - that a 429
     * from any instance pauses the deployment everywhere. The thundering herd it describes
     * preventing is precisely what has been running.
     *
     * <p>Found by fixing the identical hole in {@code ProviderHealthRegistry}, which was found by
     * looking for its keys in a rebuilt stack and seeing none.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public CooldownCache(
            @org.springframework.beans.factory.annotation.Qualifier("counterConnectionFactory")
            org.springframework.beans.factory.ObjectProvider<
                    org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory> counterFactory,
            @Value("${pointsman.routing.cooldown-seconds:5}") int cooldownSeconds,
            @Value("${pointsman.routing.cooldown-jitter-ms:2000}") long cooldownJitterMs,
            @Value("${pointsman.routing.cooldown-max-seconds:300}") long cooldownMaxSeconds,
            java.time.Clock clock,
            dev.pointsman.gateway.redis.RedisBreaker breaker) {
        this.cooldownSeconds  = cooldownSeconds;
        this.cooldownMaxSeconds = cooldownMaxSeconds;
        this.cooldownJitterMs = cooldownJitterMs;
        this.clock            = clock;
        this.breaker          = breaker;
        var factory = counterFactory.getIfAvailable();
        if (factory == null) {
            this.redis = null;
            log.info("CooldownCache: no counter store - cooldowns are instance-local, so a 429 seen "
                    + "by one gateway does not pause that deployment on the others");
            return;
        }
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        this.redis = template;
        log.info("CooldownCache: cooldowns are SHARED through the counter store");
    }

    /** The configured bench time, for projections that must not restate the default. */
    public int cooldownSeconds() {
        return cooldownSeconds;
    }

    /**
     * Marks {@code deploymentId} ({@code provider:model}) as rate-limited for the configured cooldown
     * window. Call this immediately after receiving an HTTP 429 from that deployment — only THIS
     * deployment cools, never its provider siblings (REQ-S7-03).
     */
    public void cooldown(String deploymentId) {
        cooldown(deploymentId, null);
    }

    /**
     * The same write, waiting THE AMOUNT THE PROVIDER ASKED FOR when it said one.
     *
     * <p>{@code providerAsked} is the parsed Retry-After (or reset) hint from the 429, verbatim.
     * Null - the provider said nothing usable - applies the configured default, exactly as
     * before: this adds information where information exists and never replaces the fallback.
     * A hint above {@code pointsman.routing.cooldown-max-seconds} is clamped to the ceiling and
     * the log says both numbers, so a persistent 429 loop is never a mystery about why the
     * gateway probed sooner than the provider asked. A hint under one second rounds up to one:
     * a sub-second cooldown is a probe on the next request, which is what "no cooldown" means.
     */
    public void cooldown(String deploymentId, Duration providerAsked) {
        long seconds = cooldownSeconds;
        String basis = "default";
        if (providerAsked != null && !providerAsked.isNegative() && !providerAsked.isZero()) {
            long asked = Math.max(1L, (providerAsked.toMillis() + 999) / 1000);   // ceil to seconds
            if (asked > cooldownMaxSeconds) {
                seconds = cooldownMaxSeconds;
                basis = "provider asked " + asked + "s, clamped to the " + cooldownMaxSeconds
                        + "s ceiling (pointsman.routing.cooldown-max-seconds)";
            } else {
                seconds = asked;
                basis = "provider asked " + asked + "s";
            }
        }
        if (redis != null) {
            try {
                final long ttl = seconds;
                breaker.call("cooldown-set", () -> {
                    redis.opsForValue().set(KEY_PREFIX + deploymentId, "1", Duration.ofSeconds(ttl));
                    return null;
                });
                log.info("[cooldown] {} -> cooling for {}s ({}, Redis)", deploymentId, seconds, basis);
                return;
            } catch (Exception ex) {
                log.warn("[cooldown] Redis write failed for '{}', falling back to local: {}",
                        deploymentId, ex.getMessage());
            }
        }
        // NEW-2 (b): jitter the LOCAL-fallback window so replicas that cool the same deployment during a
        // Redis outage recover at spread-out times, not in lockstep — no synchronized re-probe herd exactly
        // when Redis is already stressed. Jitter is local-only; the Redis path is the shared coordinator.
        // Cap the jitter at the cooldown window itself: a 0s cooldown stays instant, and the spread never
        // pushes recovery beyond one extra base window.
        long jitterCeil = Math.min(cooldownJitterMs, seconds * 1000L);
        long jitterMs = jitterCeil <= 0 ? 0
                : java.util.concurrent.ThreadLocalRandom.current().nextLong(jitterCeil + 1);
        localExpiry.put(deploymentId, clock.instant().plusSeconds(seconds).plusMillis(jitterMs));
        log.info("[cooldown] {} -> cooling for {}s ({}, +{}ms jitter, local)", deploymentId, seconds, basis, jitterMs);
    }

    /** Test seam: clears all LOCAL cooldowns (tests run Redis-off, so this is total there).
     *  Deterministic state reset between tests that deliberately trip 429 cooldowns. */
    public void clearAll() {
        localExpiry.clear();
    }

    /**
     * Returns {@code true} if {@code deploymentId} ({@code provider:model}) is currently cooling down
     * after a 429. A {@code false} answer means that deployment is ready to receive traffic again.
     */
    public boolean isOnCooldown(String deploymentId) {
        if (redis != null) {
            try {
                return Boolean.TRUE.equals(
                        breaker.call("cooldown-check", () -> redis.hasKey(KEY_PREFIX + deploymentId)));
            } catch (Exception ex) {
                log.warn("[cooldown] Redis read failed for '{}', falling back to local: {}",
                        deploymentId, ex.getMessage());
            }
        }
        Instant expiry = localExpiry.get(deploymentId);
        if (expiry == null) {
            return false;
        }
        if (clock.instant().isAfter(expiry)) {
            localExpiry.remove(deploymentId);
            return false;
        }
        return true;
    }
}
