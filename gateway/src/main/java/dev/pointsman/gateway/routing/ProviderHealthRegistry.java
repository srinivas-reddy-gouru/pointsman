package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.config.RoutingProperties.ProviderRateLimit;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-provider (and per-pool-member) outbound TPM/RPM tracker with a 60-second sliding window,
 * shared across gateway instances through Redis when a counter store is present.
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
 * <h2>Shared store</h2>
 * <p>With a counter store the tallies are SHARED across instances: each {@link #recordOutbound}
 * runs {@code lua/provider_tally.lua} once per subject (the provider, plus the pool member when
 * one served), which HINCRBYs the current second's bucket in two hashes,
 * {@code {ptally:<subject>}:tok} and {@code {ptally:<subject>}:req}, prunes buckets older than
 * the 60-second window and refreshes the hashes' expiry. Reads sum the shared buckets through a
 * one-second read cache ({@link #readCache}). Without Redis, or when a write or read fails, the
 * tally falls back to the instance-local buckets below (fail-open: under-counting by the instance
 * count, reset on restart) - the shape this class had before the store was shared.
 */
@Component
public class ProviderHealthRegistry {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ProviderHealthRegistry.class);

    private static final int  WINDOW_SECONDS     = 60;
    /** Shipped fraction of a declared limit the router fills before calling a provider (or a
     *  pool member) at capacity. Wired from {@code pointsman.routing.capacity-threshold} since
     *  2026-09-02; the control surface reports the live value. */
    static final double DEFAULT_CAPACITY_THRESHOLD = 0.90;

    private final double capacityThreshold;

    private final Map<String, ProviderRateLimit> limits;
    private final org.springframework.data.redis.core.StringRedisTemplate redis;
    /** Shared with every other counter-store consumer - the breaker is about the store. */
    private final dev.pointsman.gateway.redis.RedisBreaker breaker;
    /** Wall time for the one-second buckets; a stepping clock in tests. */
    private final java.time.Clock clock;

    /** The shared-store script, loaded once. Null until first use, and null forever if Redis is absent. */
    private volatile org.springframework.data.redis.core.script.RedisScript<Long> tallyScript;

    /**
     * A one-second read cache, because the READ is on the request path.
     *
     * <p>{@code QuotaFilter.isAvailable} runs per candidate, so an uncached implementation costs one
     * Redis round trip per candidate per request. Measured on this stack a round trip is roughly
     * half a millisecond to a millisecond; five candidates would therefore add two to five
     * milliseconds to a control plane whose whole measured overhead is +2.43 ms p50. That is not a
     * rounding error, it is a doubling, so the read is cached.
     *
     * <p>One second of staleness against a sixty-second window is a 1.7 percent error on the
     * headroom figure, and the figure already carries a 90 percent safety threshold. Compare what
     * it replaces: an instance-local tally is not one second stale, it is permanently wrong by the
     * instance count. A write from THIS instance evicts its own entries, so read-after-write is
     * always exact locally and only other instances' traffic can be a second late.
     */
    private final ConcurrentHashMap<String, long[]> readCache = new ConcurrentHashMap<>();

    private static final long READ_CACHE_MILLIS = 1_000L;

    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, AtomicLong>> tokenBuckets =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, AtomicLong>> requestBuckets =
            new ConcurrentHashMap<>();

    /** Test/legacy convenience: no shared store, instance-local tallies only. */
    public ProviderHealthRegistry(RoutingProperties props) {
        this(props, java.util.Optional.empty());
    }

    /** Test seam: an explicit template, so a test can hand two registries the same Redis. */
    public ProviderHealthRegistry(RoutingProperties props,
                                  java.util.Optional<org.springframework.data.redis.core.StringRedisTemplate> redis) {
        this(props, redis, new dev.pointsman.gateway.redis.RedisBreaker());
    }

    /** Test seam with an explicit breaker, for tests that are about the circuit. */
    public ProviderHealthRegistry(RoutingProperties props,
                                  java.util.Optional<org.springframework.data.redis.core.StringRedisTemplate> redis,
                                  dev.pointsman.gateway.redis.RedisBreaker breaker) {
        this(props, redis, breaker, DEFAULT_CAPACITY_THRESHOLD);
    }

    /** Test seam with an explicit capacity threshold as well. */
    public ProviderHealthRegistry(RoutingProperties props,
                                  java.util.Optional<org.springframework.data.redis.core.StringRedisTemplate> redis,
                                  dev.pointsman.gateway.redis.RedisBreaker breaker,
                                  double capacityThreshold) {
        this(props, redis, breaker, capacityThreshold, java.time.Clock.systemUTC());
    }

    /** Test seam with a clock, so a window's worth of seconds can pass without waiting for it. */
    ProviderHealthRegistry(RoutingProperties props,
                           java.util.Optional<org.springframework.data.redis.core.StringRedisTemplate> redis,
                           dev.pointsman.gateway.redis.RedisBreaker breaker,
                           double capacityThreshold, java.time.Clock clock) {
        this.limits = props.providerLimits();
        this.redis = redis.orElse(null);
        this.breaker = breaker;
        this.capacityThreshold = checkedThreshold(capacityThreshold);
        this.clock = clock;
    }

    private static double checkedThreshold(double t) {
        if (!(t > 0.0) || t > 1.0) {
            throw new IllegalArgumentException("pointsman.routing.capacity-threshold must be in (0, 1], was " + t);
        }
        return t;
    }

    /** The fraction of a declared provider limit filled before the provider counts as at capacity. */
    public double capacityThreshold() {
        return capacityThreshold;
    }

    /**
     * THE WIRED CONSTRUCTOR, and it takes the FACTORY rather than a template on purpose.
     *
     * <p>There is no {@code StringRedisTemplate} bean in this application and there never has been -
     * {@code RedisConfig}'s javadoc says so explicitly: consumers inject the factory they need by
     * qualifier and build their own operations on top. An {@code Optional<StringRedisTemplate>}
     * parameter therefore resolves to EMPTY in every real context, which means the first version of
     * this class compiled, passed its tests against a hand-built template, and then silently tallied
     * to an instance-local map in the deployed stack - the exact defect it was written to remove,
     * reintroduced one layer down. It was caught by looking for the keys in Redis after a rebuild
     * and finding none.
     *
     * <p>{@code ObjectProvider} rather than a hard dependency because the factory is
     * {@code @ConditionalOnProperty(pointsman.redis.enabled)}: with the counter store off, this
     * degrades to instance-local tallies, which is the documented posture rather than a boot
     * failure.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ProviderHealthRegistry(
            RoutingProperties props,
            @org.springframework.beans.factory.annotation.Qualifier("counterConnectionFactory")
            org.springframework.beans.factory.ObjectProvider<
                    org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory> counterFactory,
            dev.pointsman.gateway.redis.RedisBreaker breaker,
            @org.springframework.beans.factory.annotation.Value("${pointsman.routing.capacity-threshold:0.90}")
            double capacityThreshold) {
        this.limits = props.providerLimits();
        this.breaker = breaker;
        this.capacityThreshold = checkedThreshold(capacityThreshold);
        this.clock = java.time.Clock.systemUTC();
        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory factory =
                counterFactory.getIfAvailable();
        if (factory == null) {
            this.redis = null;
            log.info("ProviderHealthRegistry: no counter store - outbound tallies are instance-local "
                    + "and under-count by the number of gateway instances");
            return;
        }
        org.springframework.data.redis.core.StringRedisTemplate template =
                new org.springframework.data.redis.core.StringRedisTemplate(factory);
        template.afterPropertiesSet();
        this.redis = template;
        log.info("ProviderHealthRegistry: outbound tallies are SHARED through the counter store");
    }

    /**
     * Records that {@code promptTokens + completionTokens} tokens were sent to / received from
     * {@code providerName}. Called by {@link ModelRouter} after every successful provider response.
     */
    public void recordOutbound(String providerName, int promptTokens, int completionTokens) {
        recordOutbound(providerName, null, promptTokens, completionTokens);
    }

    /**
     * Arc G phase 4: the same call, tallied under BOTH keys.
     *
     * <p><b>Two tallies, because there are two facts and they are not the same one.</b> The
     * provider-name tally is a TOTAL - everything this gateway sends to a vendor - and it is what
     * {@link #isAvailable} and the {@code usage} strategy have always read. The member tally is one
     * KEY's own consumption, which is what a per-member ceiling is measured against. Re-keying the
     * single tally to the member instead of adding one would have zeroed every provider-name lookup
     * silently: {@code getCurrentTpm("openai")} would answer 0 forever, the quota filter would stop
     * excluding anything, and {@code usage} would rank every provider as infinitely roomy. That is
     * the same shape as the defect this codebase just fixed one layer up, so it is refused here.
     *
     * <p><b>The member tally is keyed by the MEMBER ALONE, not by (deployment, member)</b> - which
     * is deliberately UNLIKE the cooldown key. A 429 is a fact about one deployment's rate class,
     * so the cooldown is per deployment and member. A key's TPM ceiling is one number on one row
     * and every model sent through that key spends it, so the tally that number is measured
     * against must span the key's whole traffic.
     *
     * @param memberKey the pool member's stable id, or null when the provider expresses no
     *                  credentials - in which case only the provider total moves, exactly as before
     */
    public void recordOutbound(String providerName, String memberKey,
                               int promptTokens, int completionTokens) {
        long bucket = epochSecond();
        tally(providerName, bucket, promptTokens + completionTokens);
        if (memberKey != null) {
            tally(MEMBER_PREFIX + memberKey, bucket, promptTokens + completionTokens);
        }
    }

    private void tally(String key, long bucket, long tokens) {
        if (redis != null && tallyRedis(key, bucket, tokens)) {
            return;
        }
        // FAIL-OPEN, the cooldown's posture: an unreachable store degrades the tally to what it was
        // before it was shared - instance-local and under-counting - rather than refusing traffic.
        // The tally is a routing input, never an authorisation, so a wrong number costs a worse
        // routing choice and never a wrongly served or wrongly refused request.
        ConcurrentHashMap<Long, AtomicLong> tok = bucketsFor(tokenBuckets, key);
        ConcurrentHashMap<Long, AtomicLong> req = bucketsFor(requestBuckets, key);
        tok.computeIfAbsent(bucket, k -> new AtomicLong()).addAndGet(tokens);
        req.computeIfAbsent(bucket, k -> new AtomicLong()).incrementAndGet();
        // Review finding 8.10: the READ filtered old seconds out but nothing ever removed them, so a
        // subject written each second grew by 86400 entries a day for as long as the store stayed
        // down. The bound is derived from the window, not chosen: sumWindow reads seconds strictly
        // after (now - WINDOW_SECONDS), so anything at or before that cutoff is unreadable and goes.
        // Pruned on every write, a subject holds at most WINDOW_SECONDS + 1 buckets - and the
        // subjects themselves are the registry's providers and members, bounded by the operator.
        long cutoff = bucket - WINDOW_SECONDS;
        tok.keySet().removeIf(second -> second <= cutoff);
        req.keySet().removeIf(second -> second <= cutoff);
    }

    /** @return true when the shared store took the write; false to fall through to local tallies. */
    private boolean tallyRedis(String subject, long bucket, long tokens) {
        try {
            if (tallyScript == null) {
                tallyScript = org.springframework.data.redis.core.script.RedisScript.of(
                        new org.springframework.core.io.ClassPathResource("lua/provider_tally.lua"), Long.class);
            }
            breaker.call("tally-write", () -> redis.execute(tallyScript,
                    List.of(tokKey(subject), reqKey(subject)),
                    Long.toString(bucket), Long.toString(tokens),
                    Long.toString((WINDOW_SECONDS + 5) * 1000L),
                    Long.toString(bucket - WINDOW_SECONDS)));
            // Our own write is immediately visible to our own reads; other instances see it within
            // the cache TTL. Evicting here is what keeps read-after-write exact on this instance.
            readCache.remove(tokKey(subject));
            readCache.remove(reqKey(subject));
            return true;
        } catch (Exception ex) {
            log.warn("[tally] Redis write failed for '{}', falling back to local: {}", subject, ex.toString());
            return false;
        }
    }

    /**
     * The two key names for one subject, sharing one hash tag.
     *
     * <p><b>Tagged by the subject, not by a tenant</b>, and that is the ruling this slice makes. The
     * rule-counter families elsewhere want a tenant tag because a tenant's counters are reserved
     * together; these are not reserved with anything, and an outbound tally is a fact about a vendor
     * account rather than about whose traffic produced it. Every tenant's traffic to one provider
     * must land on one counter or the total stops being a total.
     *
     * <p><b>The provider key is therefore low cardinality, which is the hot-slot shape CounterKey's
     * javadoc warns against - and it is accepted here rather than avoided.</b> The warning is about
     * splitting a large keyspace onto few slots by tagging on something like a tier. This is not
     * that: there is genuinely one counter per provider, so it would be one hot key on a single
     * Redis too. It is two HINCRBYs, which Redis serves in microseconds, and the alternative
     * (sharding a provider's total across slots) would mean the total could no longer be read
     * atomically, which is the thing the counter exists to be. The member keys carry a UUID and
     * spread freely.
     */
    private static String tokKey(String subject) {
        return "{ptally:" + subject + "}:tok";
    }

    private static String reqKey(String subject) {
        return "{ptally:" + subject + "}:req";
    }

    /** Keeps a member id (a UUID) out of the provider-name namespace in the same map. A provider
     *  cannot be named this - the admin door's name regex forbids '@' - so the two cannot collide. */
    static final String MEMBER_PREFIX = "@";

    /** Tokens this one outbound KEY has spent in the last 60 seconds. */
    public long memberTpm(String memberKey) {
        return windowFor(tokenBuckets, MEMBER_PREFIX + memberKey, true);
    }

    /**
     * Remaining headroom in TOKENS for one pool member, against the ceiling declared on its row.
     *
     * <p>Absolute rather than a fraction, and a null ceiling meaning INFINITE rather than zero -
     * both the same rulings {@link #tpmHeadroom} makes for a provider, for the same reasons, and
     * against the same 90-percent threshold. Two ways of computing headroom in one class would be
     * a second limits language by accident.
     */
    public double memberTpmHeadroom(String memberKey, Long declaredTpm) {
        if (declaredTpm == null || declaredTpm <= 0) {
            return Double.MAX_VALUE;
        }
        return Math.max(0.0, declaredTpm * capacityThreshold - memberTpm(memberKey));
    }

    /**
     * Current tokens-per-minute for {@code providerName}: sum of tokens recorded in the last 60 seconds.
     * {@code 0} if no outbound calls have been recorded.
     */
    public long getCurrentTpm(String providerName) {
        return windowFor(tokenBuckets, providerName, true);
    }

    /**
     * Current requests-per-minute for {@code providerName}: sum of requests in the last 60 seconds.
     */
    public long getCurrentRpm(String providerName) {
        return windowFor(requestBuckets, providerName, false);
    }

    /**
     * Remaining TPM headroom in TOKENS - how many more this provider can take in this window before
     * it reaches the usable ceiling. This is what the {@code usage} strategy ranks by, and it is the
     * same arithmetic {@link #isAvailable} uses to answer yes or no, exposed as a quantity.
     *
     * <p><b>Absolute, deliberately, not a fraction of the ceiling.</b> The two answer different
     * questions and only one of them is a routing question. A fraction answers "who is closest to
     * being throttled", which is a health and alerting question. Routing asks "who can absorb this
     * request", and that is absolute: a provider 6 percent into a 10M limit has 8.5M tokens of room,
     * while one 1 percent into a 10k limit has 8.9k - about eight more requests. Ranking by fraction
     * would keep choosing the tiny provider for being proportionally empty and throttle it almost
     * immediately.
     *
     * <p><b>No declared limit means INFINITE headroom</b> ({@link Double#MAX_VALUE}) - that is what
     * an operator said by not declaring one, and it is the same answer {@link #isAvailable} already
     * gives for an unconfigured provider. The alternative, treating it as unrankable, would exclude
     * every provider in a deployment that declares no limits, which is the default configuration.
     */
    public double tpmHeadroom(String providerName) {
        ProviderRateLimit limit = limits.get(providerName);
        if (limit == null || limit.tpm() <= 0) {
            return Double.MAX_VALUE;
        }
        return Math.max(0.0, limit.tpm() * capacityThreshold - getCurrentTpm(providerName));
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
            long headroom = (long) (limit.tpm() * capacityThreshold) - getCurrentTpm(providerName);
            if (headroom < estimatedTokens) {
                return false;
            }
        }
        if (limit.rpm() > 0) {
            long headroom = (long) (limit.rpm() * capacityThreshold) - getCurrentRpm(providerName);
            if (headroom < 1) {
                return false;
            }
        }
        return true;
    }

    // ── Internal ─────────────────────────────────────────────────────────────────

    /** Shared-store read for one subject and metric, with the one-second cache in front. */
    private long sumRedis(String redisKey) {
        long now = System.currentTimeMillis();
        long[] cached = readCache.get(redisKey);
        if (cached != null && now - cached[1] < READ_CACHE_MILLIS) {
            return cached[0];
        }
        try {
            Map<Object, Object> raw =
                    breaker.call("tally-read", () -> redis.opsForHash().entries(redisKey));
            long cutoff = epochSecond() - WINDOW_SECONDS;
            long sum = 0;
            for (Map.Entry<Object, Object> e : raw.entrySet()) {
                long second = Long.parseLong(String.valueOf(e.getKey()));
                if (second > cutoff) {
                    sum += Long.parseLong(String.valueOf(e.getValue()));
                }
            }
            readCache.put(redisKey, new long[] { sum, now });
            return sum;
        } catch (Exception ex) {
            log.warn("[tally] Redis read failed for '{}', falling back to local: {}", redisKey, ex.toString());
            return -1;
        }
    }

    /** The shared sum when the store answers, else the instance-local one. */
    private long windowFor(ConcurrentHashMap<String, ConcurrentHashMap<Long, AtomicLong>> outer,
                           String subject, boolean tokens) {
        if (redis != null) {
            long shared = sumRedis(tokens ? tokKey(subject) : reqKey(subject));
            if (shared >= 0) {
                return shared;
            }
        }
        return sumWindow(bucketsFor(outer, subject));
    }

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

    private long epochSecond() {
        return clock.millis() / 1000;
    }

    /** How many one-second buckets the instance-local TOKEN tally holds for {@code subject} (a
     *  member subject carries {@link #MEMBER_PREFIX}). Test-only: the bound is finding 8.10. */
    int localBucketCount(String subject) {
        ConcurrentHashMap<Long, AtomicLong> buckets = tokenBuckets.get(subject);
        return buckets == null ? 0 : buckets.size();
    }
}
