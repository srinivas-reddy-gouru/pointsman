package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

/**
 * Multi-scope rate-limit orchestrator: increment-then-check across the scope chain, first-over-wins, with
 * per-strategy best-effort rollback. It depends only on the {@link RateLimitStrategy} interface (carried
 * per scope in {@link ScopeRule}) — never on {@code RedisScriptExecutor} — so the future local-buffer /
 * periodic-sync store work slots in beneath the strategies without touching this class.
 *
 * <h2>Cross-scope rollback contract</h2>
 * <ol>
 *   <li><b>Pipelined acquire.</b> The acquires for every scope are fired concurrently (multiplexed over
 *       one Lettuce connection ≈ a single round-trip) and awaited, then evaluated in scope order
 *       (key → user → app → org → global).</li>
 *   <li><b>First-over-wins.</b> The first scope <em>in order</em> that denied is the rejector, and it is
 *       what the {@link LimitResult} reports. It acquired nothing (its atomic script returned 0 without
 *       incrementing), so it is <b>never released</b>.</li>
 *   <li><b>Release every OTHER acquired scope.</b> Each scope that did acquire is rolled back via its own
 *       strategy's {@code release}, using that acquire's receipt ({@link Acquisition}) so the release
 *       targets the <b>acquire-time</b> key. Because the acquires are pipelined, a scope <em>after</em>
 *       the rejector may also have acquired; releasing <em>all</em> acquired scopes (not just those before
 *       the rejector) is the leak-free generalization of "release the scopes acquired before the failing
 *       one" — the rejector is excluded automatically since it did not acquire.</li>
 *   <li><b>Best-effort.</b> A failed release is logged and swallowed, never failing the request — the
 *       request is already being rejected, and a lost refund leaves only a tiny transient over-count that
 *       self-heals (token refill / window TTL). This errs toward under-admitting, the safe direction.
 *       Note this compounds with the window strategies' own {@code INCRBY}-then-{@code DECRBY}-on-reject
 *       transient: a concurrent request can briefly see an inflated counter and be spuriously rejected —
 *       acceptable, and again on the safe side.</li>
 * </ol>
 *
 * <h2>Store-failure partial leak is bounded, not impossible</h2>
 * The rollback above is leak-free for clean denials, but it is <b>not</b> airtight against a partial
 * infrastructure failure. If a scope's script actually incremented the counter but the connection dropped
 * before the reply returned, {@link #fireConcurrently} sees only the failure, marks that scope
 * not-acquired, and cannot release an increment it never observed — the distributed-systems classic that a
 * failed call does not prove the op didn't happen. It is rare, on the safe side (leaks toward
 * over-counting → under-admitting), and self-heals when the counter's TTL / window rolls. Rollback leaks
 * are therefore <b>bounded by the counter TTL</b> in the partial-failure case.
 */
@Component
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "true")
public class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    /** Metric extractors for {@link #scopesFor}: a level's per-metric cap as a {@code Long}, or null if unset. */
    public static final Function<Limits, Long> RPM = l -> l.rpm() == null ? null : l.rpm().longValue();
    public static final Function<Limits, Long> TPM = l -> l.tpm() == null ? null : l.tpm().longValue();

    // Acquires are fanned out on virtual threads over the multiplexed Lettuce connection (≈ one round-trip).
    // A SHARED executor (not one per call) avoids per-request allocation on the hot path. If profiling ever
    // shows the vthread hand-off dominates for the ≤5 scopes of a request, switch to native Lettuce
    // RedisAsyncCommands + awaitAll (no executor); the RateLimitStrategy seam already isolates that change
    // to the strategies + fireConcurrently.
    private final ExecutorService pipeline = Executors.newVirtualThreadPerTaskExecutor();

    @PreDestroy
    void shutdown() {
        pipeline.close();
    }

    /**
     * Acquire {@code cost} units across all {@code scopes} (the hard, pre-call path — RPM). Returns
     * {@link LimitResult#allow()} only if every scope admitted; otherwise rolls back and returns the
     * first-over-wins denial. Throws {@link RateLimitStoreException} (after rolling back the confirmed
     * acquires) if the store fails mid-acquire.
     */
    public LimitResult acquire(List<ScopeRule> scopes, long cost) {
        return acquireReserving(scopes, cost).result();
    }

    /**
     * Like {@link #acquire}, but returns the {@link AcquireOutcome} (with the per-scope receipts) so the
     * estimate-before / reconcile-after dimensions (TPM, budget) can later {@link #reconcile} to the real
     * cost. {@code cost} here is the pre-call <em>estimate</em>.
     */
    public AcquireOutcome acquireReserving(List<ScopeRule> scopes, long cost) {
        if (scopes.isEmpty()) {
            return new AcquireOutcome(LimitResult.allow(), scopes, List.of());
        }
        List<Acquisition> acquisitions = fireConcurrently(scopes, cost);

        int rejector = firstRejector(acquisitions);
        if (rejector < 0) {
            return new AcquireOutcome(LimitResult.allow(), scopes, acquisitions);
        }
        rollback(scopes, acquisitions);   // release every acquired scope; the rejector acquired nothing
        ScopeRule r = scopes.get(rejector);
        return new AcquireOutcome(LimitResult.deny(r.label(), r.strategy().name()), scopes, acquisitions);
    }

    /**
     * Correct a prior {@link #acquireReserving} to the real cost: for each acquired scope, {@code adjust}
     * the counter by {@code (actualCost − estimate)} on the acquire-time key. Best-effort (a failed adjust
     * leaves the estimate charged — a bounded error that self-heals via TTL) and a no-op on a denied
     * outcome (nothing was held).
     */
    public void reconcile(AcquireOutcome outcome, long actualCost) {
        if (!outcome.result().allowed()) {
            return;
        }
        for (int i = 0; i < outcome.scopes().size(); i++) {
            Acquisition acq = outcome.acquisitions().get(i);
            if (acq.allowed()) {
                adjustBestEffort(outcome.scopes().get(i), acq, actualCost);
            }
        }
    }

    /**
     * Release every acquired scope of a prior {@link #acquireReserving} — the cross-DIMENSION rollback used
     * by the gateway (e.g. RPM landed, then concurrency denied). No-op on a denied outcome.
     */
    public void release(AcquireOutcome outcome) {
        if (!outcome.result().allowed()) {
            return;
        }
        for (int i = 0; i < outcome.scopes().size(); i++) {
            Acquisition acq = outcome.acquisitions().get(i);
            if (acq.allowed()) {
                releaseBestEffort(outcome.scopes().get(i), acq);
            }
        }
    }

    private static int firstRejector(List<Acquisition> acquisitions) {
        for (int i = 0; i < acquisitions.size(); i++) {
            if (!acquisitions.get(i).allowed()) {
                return i;
            }
        }
        return -1;
    }

    /** Fires each scope's acquire on a virtual thread (pipelined over the shared connection) and awaits. */
    private List<Acquisition> fireConcurrently(List<ScopeRule> scopes, long cost) {
        List<Future<Acquisition>> futures = new ArrayList<>(scopes.size());
        for (ScopeRule s : scopes) {
            futures.add(pipeline.submit(() -> s.strategy().tryAcquire(s.key(), cost, s.limit())));
        }
        List<Acquisition> results = new ArrayList<>(scopes.size());
        RateLimitStoreException storeError = null;
        for (Future<Acquisition> f : futures) {
            try {
                results.add(f.get());
            } catch (Exception e) {
                results.add(Acquisition.DENIED);   // unconfirmed → treat as not-acquired (see class javadoc leak note)
                if (storeError == null) {
                    storeError = new RateLimitStoreException("rate-limit acquire failed", e);
                }
            }
        }
        if (storeError != null) {
            // Store failure mid-batch: roll back the scopes we CONFIRMED acquired, then surface it for the
            // caller's fail-open/closed policy. A scope whose increment landed but whose reply was lost
            // can't be rolled back here — that increment leaks, bounded by the counter TTL (class javadoc).
            rollback(scopes, results);
            throw storeError;
        }
        return results;
    }

    private void rollback(List<ScopeRule> scopes, List<Acquisition> acquisitions) {
        for (int i = 0; i < scopes.size(); i++) {
            Acquisition acq = acquisitions.get(i);
            if (acq.allowed()) {
                releaseBestEffort(scopes.get(i), acq);
            }
        }
    }

    private void releaseBestEffort(ScopeRule scope, Acquisition acquisition) {
        try {
            // Per-strategy release using the acquire-time receipt: token-bucket capped refund, window DECR.
            scope.strategy().release(acquisition);
        } catch (RuntimeException e) {
            log.warn("Rate-limit release failed for scope {} (non-fatal; transient over-count self-heals): {}",
                    scope.label(), e.toString());
        }
    }

    private void adjustBestEffort(ScopeRule scope, Acquisition acquisition, long actualCost) {
        try {
            scope.strategy().adjust(acquisition, actualCost);
        } catch (RuntimeException e) {
            log.warn("Rate-limit reconcile failed for scope {} (non-fatal; estimate stands, self-heals via TTL): {}",
                    scope.label(), e.toString());
        }
    }

    // ---- scope-set construction from the identity bundle ------------------------------------------

    /**
     * Builds the ordered scope set for one request from the resolved {@link IdentityBundle}:
     * key → user → app → org → global, <b>skipping null parents</b> (a standalone key with no user/app/org
     * resolves to key + global only) and skipping any level with no limit for this metric. Every counter
     * is the scope's TOTAL: one counter per scope per metric, the way budget has always counted.
     *
     * <p><b>A LIMIT MEANS WHAT IT SAYS - do not restore the model/request-type partition here.</b>
     * Counters used to be keyed {@code (scope, model, request_type)}, which silently multiplied every
     * configured cap: an org set to 100 rpm with five allowed models sustained 100 PER MODEL, and chat
     * and streaming were counted separately again - the setting was off by a factor nobody could see,
     * while budget (total-keyed) and concurrency (which ignored its model/type arguments) already
     * counted correctly. Per-model limits are DEFERRED, not removed: the limits redesign makes the
     * model a QUALIFIER a rule names deliberately, threading it back through here as an explicit
     * parameter of that rule - never as an implicit partition of every unqualified limit.
     *
     * @param metricLimit picks the metric cap from a level's {@link Limits} as a long (e.g. {@link #RPM},
     *                    or budget scaled to micros)
     * @param globalLimit the tenant-wide cap for this metric from config, or {@code null} for no global scope
     */
    public List<ScopeRule> scopesFor(IdentityBundle bundle, String metric,
                                     Function<Limits, Long> metricLimit, Long globalLimit,
                                     long windowMillis, RateLimitStrategy strategy) {
        // The metric ("rpm"/"tpm"/"budget") prefixes every scope id so each metric gets its own counter —
        // otherwise RPM and TPM (both token-bucket at the same scope) would share a Redis key.
        List<ScopeRule> scopes = new ArrayList<>(5);
        String keyScope = metric + ":" + (bundle.keyId() != null ? "key=" + bundle.keyId() : "key=anon");
        addScope(scopes, "key", keyScope, bundle.keyLimits(), metricLimit, windowMillis, strategy);
        if (bundle.userId() != null) {
            addScope(scopes, "user", metric + ":user=" + bundle.userId(), bundle.userLimits(),
                    metricLimit, windowMillis, strategy);
        }
        if (bundle.appId() != null) {
            addScope(scopes, "app", metric + ":app=" + bundle.appId(), bundle.appLimits(),
                    metricLimit, windowMillis, strategy);
        }
        if (bundle.orgId() != null) {
            addScope(scopes, "org", metric + ":org=" + bundle.orgId(), bundle.orgLimits(),
                    metricLimit, windowMillis, strategy);
        }
        if (globalLimit != null && globalLimit > 0) {
            scopes.add(new ScopeRule("global",
                    new CounterKey(metric + ":global", CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED),
                    strategy, new Limit(globalLimit, windowMillis)));
        }
        return scopes;
    }

    private static void addScope(List<ScopeRule> scopes, String label, String scopeId, Limits limits,
                                 Function<Limits, Long> metricLimit,
                                 long windowMillis, RateLimitStrategy strategy) {
        if (limits == null) {
            return;
        }
        Long limit = metricLimit.apply(limits);
        if (limit == null || limit <= 0) {
            return;   // no cap at this level for this metric → nothing to enforce here
        }
        scopes.add(new ScopeRule(label,
                new CounterKey(scopeId, CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED),
                strategy, new Limit(limit, windowMillis)));
    }
}
