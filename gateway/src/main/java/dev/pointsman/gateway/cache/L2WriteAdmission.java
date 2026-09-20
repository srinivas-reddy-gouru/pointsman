package dev.pointsman.gateway.cache;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * THE BOUND ON THE SEMANTIC CACHE'S REDIS TIER (15 September four-hour soak). Every qualifying miss added an index
 * document and a response body for 24 hours and nothing else limited them: the soak's unique prompts grew the index to
 * 2.3 million documents and 12 GB, the Redis it shared with the budget counters ran out of CPU, counter calls timed out,
 * the counter-store breaker opened and both gateways stalled.
 *
 * <p>Two layers, both decided here on a schedule and never on the request path:
 * <ul>
 *   <li><b>Document guard - a SOFT threshold:</b> L2 writes stop while the index holds
 *       {@code pointsman.cache.l2.max-documents} or more, and reopen when expiry or eviction brings it back under. The
 *       count is read every {@code pointsman.cache.l2.size-check-ms}. It can still be exceeded by the writes admitted
 *       since the last check, including writes already queued on every replica, so the cache Redis's own memory limit
 *       below is the hard bound. A queued write is rechecked when it runs, an unreadable count closes writes, and an
 *       open decision older than three check intervals reads as closed ({@code stale}): if the checks stop running, the
 *       guard does not stay open on an old answer.</li>
 *   <li><b>Store checks:</b> the cache Redis itself must bound memory - {@code maxmemory} set and an {@code allkeys-*}
 *       eviction policy ({@code volatile-*} never evicts a cache hash whose expiry command failed). Reported in health
 *       and {@code gateway.cache.l2.store_checks_failing}; with {@code store-checks=enforce} writes also stop while they
 *       fail. Report is the default because a Redis that also holds budget counters must stay {@code noeviction}.</li>
 * </ul>
 * A closed write is a cache entry not made - counted as {@code gateway.cache.store.skipped} by reason - never a slower
 * or refused response. Writes stay closed until the first check has run.
 */
public class L2WriteAdmission implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(L2WriteAdmission.class);

    public enum Mode { REPORT, ENFORCE }

    /** Policies that evict any key under memory pressure. */
    static final Set<String> EVICTING_POLICIES = Set.of("allkeys-lru", "allkeys-lfu", "allkeys-random");

    /**
     * The cache Redis store check. {@code readable} separates two things the gate used to collapse into one
     * failing state: a configuration that WAS read and is wrong, and a configuration that could not be read at
     * all. The first is evidence; the second is the absence of evidence, and answering them the same way is what
     * made a command timeout close writes for a whole check interval.
     */
    record StoreCheck(boolean passing, boolean readable, List<String> failures) {
        StoreCheck(boolean passing, List<String> failures) {
            this(passing, true, failures);
        }

        /** The configuration could not be read: not passing, and not evidence of anything. */
        static StoreCheck unreadable(String cause) {
            return new StoreCheck(false, false, List.of("cache Redis configuration unreadable: " + cause));
        }
    }

    /**
     * The bounded-tolerance state, for both readings the gate depends on. Grouped because they are one idea
     * applied twice: a reading that failed to arrive is not a reading that came back bad.
     *
     * @param consecutiveUnknowns  unreadable document counts so far, this one included
     * @param tolerance            how many consecutive unreadable readings are tolerated, of either kind
     * @param lastKnown            the last document count actually read, or negative if none has been
     * @param consecutiveUnreadableConfigs unreadable configuration reads so far, this one included
     * @param lastConfigPassed     whether the last configuration that WAS read passed its checks
     */
    record Tolerance(int consecutiveUnknowns, int tolerance, long lastKnown,
                     int consecutiveUnreadableConfigs, boolean lastConfigPassed) { }

    record Decision(boolean admits, String reason, long documents, StoreCheck storeCheck, long checkedAtMillis) { }

    private final LongSupplier documentCount;
    /** Consecutive unreadable counts, and the last one that was readable: the bounded-tolerance state. */
    private int consecutiveUnknowns;
    private long lastKnownDocuments = -1;
    /** The same bounded tolerance for the configuration read, which times out for the same reason. */
    private int consecutiveUnreadableConfigs;
    private boolean lastConfigPassed;
    private int unknownTolerance;
    private final Supplier<Map<String, String>> redisConfig;
    private final long maxDocuments;
    private final Mode mode;
    private final long staleAfterMillis;
    private final LongSupplier clock;
    private final AtomicReference<Decision> last = new AtomicReference<>(
            new Decision(false, "not_checked", -1, new StoreCheck(false, List.of("not checked yet")), 0));

    public L2WriteAdmission(LongSupplier documentCount, Supplier<Map<String, String>> redisConfig,
                            long maxDocuments, String mode, MeterRegistry meters) {
        this(documentCount, redisConfig, maxDocuments, mode, meters, 30_000, System::currentTimeMillis);
    }

    /** Consecutive unreadable counts tolerated before writes close; three, matching the staleness guard's three
     *  missed checks, so the two bounds agree instead of each implying a different one. */
    static final int DEFAULT_UNKNOWN_TOLERANCE = 3;

    public L2WriteAdmission(LongSupplier documentCount, Supplier<Map<String, String>> redisConfig,
                            long maxDocuments, String mode, MeterRegistry meters,
                            long staleAfterMillis, LongSupplier clock) {
        this(documentCount, redisConfig, maxDocuments, mode, meters, staleAfterMillis, clock, DEFAULT_UNKNOWN_TOLERANCE);
    }

    public L2WriteAdmission(LongSupplier documentCount, Supplier<Map<String, String>> redisConfig,
                            long maxDocuments, String mode, MeterRegistry meters,
                            long staleAfterMillis, LongSupplier clock, int unknownTolerance) {
        if (unknownTolerance < 0) {
            throw new IllegalArgumentException("pointsman.cache.l2.size-unknown-tolerance must be zero or more");
        }
        this.unknownTolerance = unknownTolerance;
        if (maxDocuments < 1) {
            throw new IllegalArgumentException("pointsman.cache.l2.max-documents must be positive");
        }
        if (staleAfterMillis < 1) {
            throw new IllegalArgumentException("the cache write admission's staleness limit must be positive");
        }
        this.documentCount = documentCount;
        this.redisConfig = redisConfig;
        this.maxDocuments = maxDocuments;
        this.mode = Mode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
        this.staleAfterMillis = staleAfterMillis;
        this.clock = clock;
        Gauge.builder("gateway.cache.l2.documents", last, r -> r.get().documents())
                .description("Documents in the semantic cache index at the last check (-1 = unknown)").register(meters);
        Gauge.builder("gateway.cache.l2.writes_admitted", this, a -> a.admitsWrite() ? 1 : 0)
                .description("1 while new semantic cache L2 writes are admitted").register(meters);
        Gauge.builder("gateway.cache.l2.store_checks_failing", last, r -> r.get().storeCheck().passing() ? 0 : 1)
                .description("1 while the cache Redis lacks maxmemory or an allkeys eviction policy").register(meters);
    }

    /** The cache Redis bounds memory: a positive maxmemory and an allkeys eviction policy. */
    static StoreCheck storeCheck(String maxmemory, String policy) {
        List<String> failures = new ArrayList<>();
        long bytes;
        try {
            bytes = maxmemory == null ? 0 : Long.parseLong(maxmemory.trim());
        } catch (NumberFormatException e) {
            bytes = 0;
        }
        if (bytes <= 0) {
            failures.add("maxmemory is " + (maxmemory == null ? "unreadable" : maxmemory)
                    + ": the cache Redis has no memory bound");
        }
        if (policy == null || !EVICTING_POLICIES.contains(policy.trim())) {
            failures.add("maxmemory-policy is " + (policy == null ? "unreadable" : policy)
                    + ", not an allkeys eviction policy");
        }
        return new StoreCheck(failures.isEmpty(), List.copyOf(failures));
    }

    /** {@code documents} below zero means the count could not be read. Kept for callers that tolerate nothing. */
    static Decision decide(long documents, long maxDocuments, StoreCheck check, Mode mode, long checkedAtMillis) {
        return decide(documents, maxDocuments, check, mode, checkedAtMillis, Integer.MAX_VALUE, 0, -1);
    }

    /**
     * The same decision, tolerating a BOUNDED run of unreadable counts.
     *
     * <p>The count is read with {@code FT.SEARCH <index> * LIMIT 0 0}, and on a busy cache store that query can
     * exceed {@code op-timeout-ms}. Closing writes on a single timed-out sample costs a whole check interval of
     * write availability for a momentary read failure: the 20 September six-hour run lost about four percent of its
     * window that way, in episodes of exactly one interval, while the store sat at a third of its memory and a
     * third of its document cap.
     *
     * <p>Tolerating a few missed checks is the SAME class of exposure the gate already accepts by design - writes
     * between checks are unchecked too - and it is bounded twice: by {@code unknownTolerance} consecutive misses,
     * and by requiring the last count that WAS read to sit below ninety percent of the cap. Near the cap, or with
     * no count ever read, an unknown count still closes writes immediately, because that is when the number
     * matters.
     *
     * @param consecutiveUnknowns how many unreadable counts have preceded this one, this one included
     * @param lastKnown           the last count actually read, or negative if none has been
     */
    static Decision decide(long documents, long maxDocuments, StoreCheck check, Mode mode, long checkedAtMillis,
                           int consecutiveUnknowns, int unknownTolerance, long lastKnown) {
        // Configuration tolerance OFF: lastConfigPassed false means an unreadable configuration still closes.
        return decide(documents, maxDocuments, check, mode, checkedAtMillis,
                new Tolerance(consecutiveUnknowns, unknownTolerance, lastKnown, 0, false));
    }

    /**
     * The decision, with bounded tolerance for BOTH readings.
     *
     * <p>The 20 September six-hour run closed writes 136 times on one replica while the store sat at a third of
     * its cap and a seventh of its memory. Every one of those closures was a Redis command timing out: 82 on the
     * {@code FT.SEARCH} that counts documents, and 54 on the {@code CONFIG GET} that reads the memory bound - and
     * not one of the 54 reported an actual misconfiguration. One cause, two expressions, so one answer: a reading
     * that failed to ARRIVE is not a reading that came back bad, and the gate waits for the next one.
     *
     * <p>Bounded in both cases, because the gate must still close when it should. The document count tolerates a
     * run only while the last count read sits below ninety percent of the cap. The configuration tolerates a run
     * only while the last configuration read PASSED - a store that was already misconfigured, or was never read
     * at all, closes writes on the spot.
     */
    static Decision decide(long documents, long maxDocuments, StoreCheck check, Mode mode, long checkedAtMillis,
                           Tolerance t) {
        boolean configTolerated = false;
        if (mode == Mode.ENFORCE && !check.passing()) {
            configTolerated = !check.readable() && t.lastConfigPassed()
                    && t.consecutiveUnreadableConfigs() <= t.tolerance();
            if (!configTolerated) {
                return new Decision(false, "store_checks", documents, check, checkedAtMillis);
            }
        }
        if (documents < 0) {
            boolean headroom = t.lastKnown() >= 0 && t.lastKnown() < maxDocuments - maxDocuments / 10;
            if (t.consecutiveUnknowns() <= t.tolerance() && headroom) {
                return new Decision(true, "size_unknown_tolerated", documents, check, checkedAtMillis);
            }
            return new Decision(false, "size_unknown", documents, check, checkedAtMillis);
        }
        if (documents >= maxDocuments) {
            return new Decision(false, "full", documents, check, checkedAtMillis);
        }
        return new Decision(true, configTolerated ? "store_checks_unreadable_tolerated" : "open",
                documents, check, checkedAtMillis);
    }

    @Scheduled(initialDelayString = "0", fixedDelayString = "${pointsman.cache.l2.size-check-ms:10000}")
    public void check() {
        long documents;
        try {
            documents = documentCount.getAsLong();
        } catch (RuntimeException e) {
            documents = -1;
        }
        StoreCheck storeCheck;
        try {
            Map<String, String> config = redisConfig.get();
            storeCheck = storeCheck(config.get("maxmemory"), config.get("maxmemory-policy"));
        } catch (RuntimeException e) {
            storeCheck = StoreCheck.unreadable(e.getClass().getSimpleName());
        }
        if (documents < 0) {
            consecutiveUnknowns++;
        } else {
            consecutiveUnknowns = 0;
            lastKnownDocuments = documents;
        }
        if (storeCheck.readable()) {
            consecutiveUnreadableConfigs = 0;
            lastConfigPassed = storeCheck.passing();
        } else {
            consecutiveUnreadableConfigs++;
        }
        Decision decision = decide(documents, maxDocuments, storeCheck, mode, clock.getAsLong(),
                new Tolerance(consecutiveUnknowns, unknownTolerance, lastKnownDocuments,
                        consecutiveUnreadableConfigs, lastConfigPassed));
        Decision previous = last.getAndSet(decision);
        if (previous.admits() != decision.admits()) {
            if (decision.admits()) {
                log.info("semantic cache L2 writes OPEN: {} of {} documents", documents, maxDocuments);
            } else {
                log.warn("semantic cache L2 writes CLOSED ({}): {} of {} documents; store checks {}",
                        decision.reason(), documents, maxDocuments, storeCheck.failures());
            }
        }
        if ("not_checked".equals(previous.reason()) || previous.storeCheck().passing() != storeCheck.passing()) {
            if (storeCheck.passing()) {
                log.info("cache Redis store checks PASS: memory is bounded with an allkeys eviction policy");
            } else {
                log.warn("cache Redis store checks FAIL ({}): {}. {}", mode.name().toLowerCase(Locale.ROOT),
                        storeCheck.failures(), mode == Mode.ENFORCE
                                ? "New semantic cache L2 writes stop until they pass."
                                : "L2 writes continue; the document guard is the only bound.");
            }
        }
    }

    private boolean stale(Decision decision) {
        return clock.getAsLong() - decision.checkedAtMillis() > staleAfterMillis;
    }

    /** Whether a new L2 write may be made now: an open decision that is not stale. */
    public boolean admitsWrite() {
        Decision decision = last.get();
        return decision.admits() && !stale(decision);
    }

    /** Why writes are closed ({@code open} when they are not; {@code stale} when the checks stopped running). */
    public String reason() {
        Decision decision = last.get();
        return decision.admits() && stale(decision) ? "stale" : decision.reason();
    }

    @Override
    public Health health() {
        Decision decision = last.get();
        return Health.up()
                .withDetail("mode", mode.name().toLowerCase(Locale.ROOT))
                .withDetail("writesAdmitted", admitsWrite())
                .withDetail("reason", reason())
                .withDetail("documents", decision.documents())
                .withDetail("maxDocuments", maxDocuments)
                .withDetail("lastCheckAgeMs", decision.checkedAtMillis() == 0 ? -1 : clock.getAsLong() - decision.checkedAtMillis())
                .withDetail("storeChecksPassing", decision.storeCheck().passing())
                .withDetail("storeCheckFailures", decision.storeCheck().failures())
                .build();
    }
}
