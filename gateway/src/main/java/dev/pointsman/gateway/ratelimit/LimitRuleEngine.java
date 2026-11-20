package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.LimitAction;
import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitAttribute;
import dev.pointsman.gateway.core.limit.LimitCounter;
import dev.pointsman.gateway.core.limit.LimitResolver;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.redis.RedisScriptExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * THE LIMITS ENGINE - the rules, deciding alone. Born as {@code LimitCountingShadow}, which
 * counted rule counters BESIDE the column counters and compared them; the comparison earned the
 * flip, the flip retired the columns, and what remains is the decider: resolve the rules, reserve
 * atomically across every counter a request touches, refuse where a counter lacks room, reconcile
 * to the truth at every exit.
 *
 * <h2>The lifecycle</h2>
 * Everything reserves at ATTEMPT in one atomic script ({@code limit_rule_reserve.lua}),
 * CHECK-THEN-APPLY: requests cost one (attempts burn only when the whole reservation fits -
 * all-or-nothing), tokens and cost reserve their estimates, and the script returns the verdict
 * plus the TIGHTEST remaining per metric (the headers' numbers). Reconciliation is PER-COUNTER,
 * a decision: each reserved counter moves to the truth - down as a capped refund when the estimate
 * ran high, up as an extra consume when the actual ran past it ({@code TokenBucketStrategy#adjust},
 * {@code touchCost}); a counter the reconcile never reached keeps its estimate. Adjusts go through
 * token-bucket EXPLICITLY - the shape the atomic reserve writes.
 *
 * <h2>The engine reads the action</h2>
 * Each counter carries its rule's action, collapsed here to a per-counter GATE flag the script
 * takes with the counter's other arguments - a four-valued channel: BLOCK gates (checked, can
 * refuse), WARN counts only (never vetoes, never in the remaining; a crossing comes back as a
 * counter and a log line naming the rule, the scope and the number crossed), THROTTLE gates
 * softly - short of room it reports its TIME-TO-ROOM, derived from the counter's own refill -
 * and DEGRADE reports THAT IT CROSSED: the caller re-enters the decision as the rule's named
 * substitute (single hop; the spent rule then counts on but fires never). Precedence, stated:
 * REFUSED &gt; DEGRADE &gt; WAIT &gt; RESERVED - a crossed block refuses whatever else crossed,
 * and a crossed degrade outranks a short throttle (the substitute's re-entry evaluates the wait
 * afresh). HALT_SESSION rides the script as a BLOCK ({@code gateFlagOf}); what it adds is the
 * marker the next section describes, written by {@code reserveGroup} when the refusing counter
 * carries a halt duration ({@code haltMillisOf}).
 *
 * <h2>Halt-session persists a refusal</h2>
 * A crossing HALT_SESSION counter refuses like a block AND writes a marker against
 * (credential, session) with a lifetime of exactly the rule's duration; every later request
 * carrying that session refuses BEFORE any counter is touched, with the remaining halt as its
 * retry hint. The marker is credential-scoped because callers choose their session values -
 * unscoped, one caller halting their session would halt a stranger's. A session limit is an
 * ops control inside a credential, never a security boundary (the header-read site holds the
 * full sentence), so the marker fails OPEN: unreadable, the halt does not bite.
 *
 * <h2>Throttle holds once, then a FRESH attempt decides</h2>
 * A reported wait within the platform bound ({@link RateLimitProperties#getThrottleMaxHoldMillis})
 * means {@link #settleHold hold}, then re-run the WHOLE reservation - nothing was reserved
 * while the request slept, so the room may have been taken and the re-attempt decides, never
 * the first attempt's assumption. One hold per request, never a loop: a re-attempt still short
 * refuses, and a wait past the bound refuses without holding - both with the DERIVED wait as
 * the retry hint, so the caller learns the real number rather than the bound. The hold is a
 * separate step ({@code attempt} reports, the controller settles) because the wait must happen
 * inside the concurrency slot, which the controller takes after the decision.
 *
 * <h2>Failure posture</h2>
 * A store failure NEVER propagates: the engine yields no verdict, rate limits fail OPEN (the
 * columns' own posture), and the budget gate fails CLOSED through the ledger oracle when
 * {@link Count#storeErrored()} says the store was unreachable - spend must never run unbounded.
 *
 * <h2>Key distribution, reported</h2>
 * A multi-key EVAL requires all keys in one hash slot under Redis Cluster, and the counters a
 * request touches belong to DIFFERENT rules. {@link CounterSlot} groups them: every rule counter
 * key carries a hash tag - a tenant-derived one for a rule inside a single tenant's subtree,
 * {@code CounterSlot#PLATFORM_TAG} for a supra-tenant rule ({@code CounterSlot#isSupraTenant}) -
 * so a request touches at most two slots, and {@code reserveOnce} reserves them as two calls,
 * the platform ceiling first and the tenant's counters second, releasing the ceiling's
 * reservation when the tenant call refuses.
 *
 * <h2>Each calendar period is its own key, and it expires</h2>
 * Cost buckets bake the period id into the key; every touch (re)sets a TTL of the period's
 * remaining time plus three days' grace, so late reconciliation still lands and old buckets die
 * on their own.
 */
@Component
public class LimitRuleEngine {

    private static final Logger log = LoggerFactory.getLogger(LimitRuleEngine.class);

    static final String ERRORS = "pointsman.limits.engine.errors";
    static final String WOULD_REFUSE = "pointsman.limits.engine.would_refuse";
    static final String WARNED = "pointsman.limits.warned";
    static final String THROTTLED = "pointsman.limits.throttled";
    static final String DEGRADED = "pointsman.limits.degraded";
    static final String SESSION_HALTED = "pointsman.limits.session_halted";
    static final String KEY_PREFIX = "limitrule:";
    static final String HALT_PREFIX = "sessionhalt:";

    /** How long a cost bucket outlives its period: generous against late reconciliation
     *  (which arrives in seconds to minutes), cheap to hold. */
    public static final long BUCKET_GRACE_MILLIS = 3 * 86_400_000L;

    private static final BigDecimal MICROS = new BigDecimal(1_000_000);

    private final LimitRuleSnapshot snapshot;
    private final RateLimitProperties props;
    private final ObjectProvider<RateLimitStrategyRegistry> strategies;
    private final ObjectProvider<RedisScriptExecutor> redis;
    private final MeterRegistry meters;
    private final java.time.Clock clock;
    private final PlatformCeilingRules platformCeiling;
    private final DefaultKeyCeilingRules defaultKeyCeiling;
    private final ModelRuleRefusalMemory refusalMemory;
    private final BudgetTrustStore trustStore;
    private final BudgetEpochActivator activator;
    /** Slice S2 measurement prototype (flag off by default): the durable reservation manifest, written in line. */
    private volatile ReservationManifest manifest;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReservationManifest(ReservationManifest manifest) {
        this.manifest = manifest;
    }
    /**
     * The reservation marker's lifetime (design 6a, R2; v1 qualification Q02.04). A resolver may read a MISSING marker as
     * "the reserve never applied" only well inside this lifetime (ReservationResolver); past it the reservation stays
     * held and is reported, never assumed.
     */
    private volatile long reserveMarkerTtlMillis = DEFAULT_RESERVE_MARKER_TTL_MILLIS;
    public static final long DEFAULT_RESERVE_MARKER_TTL_MILLIS = 3_600_000L;
    /** The reserve script's answer when the reservation's marker already exists: nothing was written. */
    static final long RESERVE_RESOLVED = -2L;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReserveMarkerTtlMillis(
            @org.springframework.beans.factory.annotation.Value("${pointsman.budget.manifest.reserve-marker-ttl-ms:3600000}") long ttlMillis) {
        if (ttlMillis < 60_000) {
            throw new IllegalStateException("pointsman.budget.manifest.reserve-marker-ttl-ms must be at least 60000, was "
                    + ttlMillis + ": the resolver needs the marker to outlive its resolve delay by a wide margin");
        }
        this.reserveMarkerTtlMillis = ttlMillis;
    }

    /** fast-refusal v6 (12 Nov 2026): the PREPARE write's deadline, counted from the request's arrival
     *  ({@link ManifestPrepareDeadline}); null = no deadline (unit construction, or the setting at 0). */
    private volatile ManifestPrepareDeadline prepareDeadline;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrepareDeadlineMillis(
            @org.springframework.beans.factory.annotation.Value("${pointsman.budget.manifest.prepare-deadline-ms:2000}") long millis) {
        if (millis < 0) {
            throw new IllegalStateException("pointsman.budget.manifest.prepare-deadline-ms must be 0 (off) or positive, was " + millis);
        }
        this.prepareDeadline = millis == 0 ? null : new ManifestPrepareDeadline(meters, millis);
    }

    /** One reservation's marker, on its tag's slot: written by the reserve script, read by reservation_release.lua. */
    public static String reserveMarkerKey(String tag, java.util.UUID requestId) {
        return CounterSlot.tagged(tag, "rsv:" + requestId);
    }

    private volatile RedisScript<String> releaseScript;
    private volatile RedisScript<Long> costScript;
    private volatile RedisScript<Long> haltSetScript;
    private volatile RedisScript<Long> haltCheckScript;
    @SuppressWarnings("rawtypes")
    private volatile RedisScript<java.util.List> reserveScript;

    public LimitRuleEngine(LimitRuleSnapshot snapshot, RateLimitProperties props,
                           ObjectProvider<RateLimitStrategyRegistry> strategies,
                           ObjectProvider<RedisScriptExecutor> redis, MeterRegistry meters,
                           java.time.Clock clock, PlatformCeilingRules platformCeiling,
                           DefaultKeyCeilingRules defaultKeyCeiling, BudgetTrustStore trustStore) {
        this.trustStore = trustStore;
        this.activator = new BudgetEpochActivator(trustStore, meters, clock);
        this.snapshot = snapshot;
        this.props = props;
        this.strategies = strategies;
        this.redis = redis;
        this.meters = meters;
        this.clock = clock;
        this.platformCeiling = platformCeiling;
        this.defaultKeyCeiling = defaultKeyCeiling;
        this.refusalMemory = new ModelRuleRefusalMemory(clock);
        // Every stage's error counter registered at construction, exported at zero: a soak that saw no
        // pointsman_limits_engine_errors_total{stage="reconcile"} could not tell "no failure" from "not exported".
        for (String stage : List.of("reconcile", "attempt", "attempt_model", "hold", "release-ceiling", "halt-check", "halt-set",
                "manifest_transition", "manifest_settle", "manifest_unsupported")) {
            meters.counter(ERRORS, "stage", stage);
        }
    }

    /** One attributable line a minute while reconciles keep failing (see {@link Count#reconcile}). */
    private static final dev.pointsman.gateway.observability.RateLimitedLog RECONCILE_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);
    /** Slice S3: one attributable line a minute when a reservation cannot be recorded ADMITTED. */
    private static final dev.pointsman.gateway.observability.RateLimitedLog MANIFEST_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);

    /** The model-rule refusal memory this engine WRITES at moment-two refusals; the
     *  pre-strategy narrowing ({@code BudgetGate.filterRuleBlocked}) only READS it. */
    public ModelRuleRefusalMemory refusalMemory() {
        return refusalMemory;
    }

    /** Money -> micros (millionths), rounded to the nearest micro. (The arithmetic of the retired
     *  {@code BudgetDimension}, inherited here when the column dimension went.) */
    public static long toMicros(BigDecimal cost) {
        return cost.multiply(MICROS).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    /** One request's rule-side decision and accounting: everything reserved atomically at
     *  attempt, reconciled exactly once at completion. INERT when the engine is off. */
    public final class Count {
        private final List<Tracked> requests = new ArrayList<>(4);
        private final List<Tracked> tokens = new ArrayList<>(4);
        private final List<TrackedCost> costs = new ArrayList<>(4);
        /** Slice S2 (flag): the manifest rows this count wrote, and what the reserve actually did to them. */
        List<java.util.UUID> manifestIds;
        /** The request the manifest rows belong to; names the reservation's marker. */
        java.util.UUID manifestRequestId;
        /** The marker the reserve wrote (design 6a, R2), when it wrote one; releases go through it, exactly once. */
        String reserveMarkerKey;
        List<ReservationManifest.Entry> manifestEntries;
        String manifestTag;
        ReservationManifest.Transition manifestState;
        long manifestGeneration;
        /** Slice S3: the reservation was made and its durable ADMITTED record could not be written (the failure's
         *  class); the verdict is then UNRECORDED and nothing dispatches. */
        private String unrecorded;
        private boolean releasing;
        /** gb1 (12 Nov 2026): a NON-FINAL price level of a group's descending reservation (RequestAdmission). A refusal
         *  here is not the request's refusal - a lower level follows - so it halts no session and counts on its own
         *  meter. Nothing else differs: the reserve is the same all-or-nothing script. */
        private boolean priceProbe;

        /**
         * The refund seam's exit (RequestAdmission.refund): tokens and cost to the truth for a request that reached no
         * provider, and the manifest rows RELEASED - never SETTLED with a zero charge, which would read as a served
         * request that cost nothing. Idempotent with reconcile through the same once-flag.
         */
        public void release() {
            releasing = true;
            reconcile(0, BigDecimal.ZERO);
        }
        private final AtomicBoolean done = new AtomicBoolean();
        /** What the store did with this count's release, for the manifest rows' pending intent; null while unknown. */
        private String releaseOutcome;
        private String wouldRefuse;
        private boolean storeErrored;
        /** A reserve call LEFT this gateway (it returned, or failed after it may have reached the store). False when
         *  every failure happened before a send - the open breaker's local rejection above all - so nothing can have
         *  applied (v1 qualification gate 4, Q04.01). */
        private boolean reserveSent;
        /** Rule resolution ran to the end, so {@link #costs} is complete. See {@link #enforcingCostCaps}. */
        private boolean resolutionComplete;
        private long rpmRemaining = Long.MAX_VALUE;
        private long tpmRemaining = Long.MAX_VALUE;
        private long budgetRemainingMicros = Long.MAX_VALUE;

        private long estimatedTokens;         // stashed at attempt for the hold's re-attempt
        private BigDecimal estimatedCost;
        private long pendingHoldMillis;       // a throttle's derived wait, awaiting settleHold
        private String pendingHoldLabel;
        private long retryAfterMillis;        // a throttled refusal's derived wait (the hint)
        private java.util.UUID spentDegradeRule;   // the rule whose crossing caused THIS attempt
        private String pendingDegradeTo;      // a crossed degrade rule's named target
        private java.util.UUID pendingDegradeRuleId;
        private boolean degradeExhausted;     // a second-hop degrade crossed: refused, disclosed
        private String sessionHaltKey;        // (credential, session) - where a halt would live
        private Object refusedEntry;          // the Tracked/TrackedCost that refused (memory key)
        private Object pendingHoldEntry;      // the throttle entry behind a pending hold
        private BudgetTrustStore.FenceReason fenced;   // a gating cost counter is not trusted

        private Count() {
        }

        /**
         * Has one slot's reservation already settled this request? Refused, fenced, degrading,
         * holding, or the store gave no verdict at all - each means the second call must not run
         * and, if the FIRST call reserved anything, that it has to be given back.
         */
        private boolean decided() {
            return wouldRefuse != null || fenced != null || pendingDegradeTo != null
                    || pendingHoldMillis > 0 || storeErrored || unrecorded != null;
        }

        /** Slice S3: why the admission could not be recorded durably, or null. */
        public String unrecorded() {
            return unrecorded;
        }

        /**
         * Slice S3: the reservation this request's settlement record settles - the ADMITTED rows with what the
         * pre-S4 Redis adjustment ({@link #reconcile}) actually did to each counter - or null when there is nothing a
         * settlement could settle (flag off, refused, unknown, released). Read AFTER reconcile, by the recorder, which
         * journals it inside the settled record (design section 6b: the record precedes the transaction it replays).
         */
        public dev.pointsman.gateway.tenancy.SettlementReservation settlementReservation() {
            if (manifestState != ReservationManifest.Transition.ADMITTED || manifestEntries == null) {
                return null;
            }
            dev.pointsman.gateway.tenancy.SettlementReservation s = new dev.pointsman.gateway.tenancy.SettlementReservation();
            s.tag = manifestTag;
            s.generation = manifestGeneration;
            for (int i = 0; i < manifestEntries.size(); i++) {
                ReservationManifest.Entry e = manifestEntries.get(i);
                dev.pointsman.gateway.tenancy.SettlementReservation.Counter c = new dev.pointsman.gateway.tenancy.SettlementReservation.Counter();
                c.counterReservationId = e.counterReservationId();
                c.counterKey = e.counterKey();
                c.ruleId = e.ruleId();
                c.bucketId = e.bucketId();
                c.periodStartMs = e.periodStart().toEpochMilli();
                c.periodEndMs = e.periodEnd().toEpochMilli();
                c.reservedMicros = e.reservedMicros();
                c.upperBoundMicros = e.upperBoundMicros();
                c.generation = manifestGeneration;
                c.legacyAdjustment = i < costs.size() ? costs.get(i).legacyAdjustment : "NONE";
                s.counters.add(c);
            }
            return s;
        }

        /** Why a gating cost counter could not be trusted, or null. A fenced request refuses
         *  {@code 503 budget_recovering}: the store answered that its balance cannot be believed. */
        public BudgetTrustStore.FenceReason fenceReason() {
            return fenced;
        }

        /** True when a degrade rule crossed: nothing is reserved, and the caller re-enters the
         *  decision as {@link #degradeTo()} - through the SAME resolution (the allow-set is
         *  enforced there) and the same admission, with {@link #degradeRuleId()} spent. */
        public boolean degradePending() {
            return pendingDegradeTo != null;
        }

        /** The crossed degrade rule's named target. */
        public String degradeTo() {
            return pendingDegradeTo;
        }

        /** The crossed rule - passed back as the SPENT rule on the re-entered attempt, where
         *  its counter counts on but fires never (the substitution IS its enforcement). */
        public java.util.UUID degradeRuleId() {
            return pendingDegradeRuleId;
        }

        /** True when this refusal is a SECOND-HOP degrade: the hop was spent and another
         *  degrade rule crossed - refused rather than served past a crossed number, and the
         *  disclosure says why. */
        public boolean degradeExhausted() {
            return degradeExhausted;
        }

        /** gb2: the counter that refused, degraded or held this attempt is a COST counter - the only crossing a
         *  cheaper price level can change. A rate crossing, a standing halt, a fence or a store error is not. */
        public boolean costCrossing() {
            return (pendingHoldMillis > 0 ? pendingHoldEntry : refusedEntry) instanceof TrackedCost;
        }

        /** True when a throttle counter reported a wait: nothing is reserved, and the caller
         *  must {@link #settleHold} once it holds the concurrency slot. */
        public boolean holdPending() {
            return pendingHoldMillis > 0;
        }

        /** A throttled refusal's DERIVED wait (time-to-room), for the Retry-After hint - the
         *  real number, never the bound. Zero when this refusal derived no wait. */
        public long retryAfterMillis() {
            return retryAfterMillis;
        }

        /** The tightest post-reserve requests remaining across the GATING rule counters, or
         *  {@link Long#MAX_VALUE} when no gating rule spoke for the metric (the emitters
         *  suppress it). A warn counter's number never appears here - it will not stop anyone. */
        public long rpmRemaining() {
            return rpmRemaining;
        }

        /** The tightest post-reserve tokens remaining - MAX_VALUE when no gating rule spoke. */
        public long tpmRemaining() {
            return tpmRemaining;
        }

        /** The tightest budget remaining as money, or empty when no gating cost rule spoke.
         *  Mid-period this is what is left of the calendar period. */
        public java.util.Optional<BigDecimal> budgetRemaining() {
            return budgetRemainingMicros == Long.MAX_VALUE
                    ? java.util.Optional.empty()
                    : java.util.Optional.of(BigDecimal.valueOf(budgetRemainingMicros, 6));
        }

        /** The counter the atomic reservation reported as out of room ({@code metric:level}),
         *  or null when everything reserved. This IS the admission decision. */
        public String wouldRefuse() {
            return wouldRefuse;
        }

        /** True when the counter store was unreachable: no verdict exists. Rate limits fail
         *  OPEN; the budget gate fails CLOSED on {@link #enforcingCostCaps}. */
        public boolean storeErrored() {
            return storeErrored;
        }

        /**
         * How many ENFORCING cost caps (block, halt, throttle, degrade - not warn) this request resolved, or -1 when
         * resolution did not complete and applicability is unknown. Decided from the in-memory rule snapshot before the
         * counter store is touched, so it stays true when the store then fails: under {@code failure-mode=deny} the
         * budget gate refuses on it without reading the ledger (review of the 15 September stores smoke, where refusals
         * held every pooled database connection in historical spend sums).
         */
        public int enforcingCostCaps() {
            if (!resolutionComplete) {
                return -1;
            }
            return (int) costs.stream().filter(c -> !"0".equals(c.gateFlag)).count();
        }

        /** The cost decision for the budget gate: UNSPOKEN when no cost rule resolved (no
         *  budget is configured for this identity) OR when the store was unreachable (the gate
         *  then consults the oracle), REFUSE when the reservation ran out, ADMIT otherwise. */
        public RuleCostVerdict costVerdict() {
            if (fenced != null) {
                return RuleCostVerdict.FENCED;
            }
            if (unrecorded != null) {
                return RuleCostVerdict.UNRECORDED;   // reserved, not durably ADMITTED: refuse before any dispatch
            }
            if (costs.isEmpty() || storeErrored) {
                return RuleCostVerdict.UNSPOKEN;
            }
            return wouldRefuse != null ? RuleCostVerdict.REFUSE : RuleCostVerdict.ADMIT;
        }

        /**
         * Adjust tokens and cost to the truth. Idempotent: several exits may pass the same request out; the first one
         * counts. NEVER throws.
         *
         * <p>WHAT A FAILURE HERE MEANS (characterised 17 September, wording corrected 18 September). A reserve
         * charges the estimate up front; this applies {@code actual - reserved}, token bucket first, then each cost
         * counter. When a call fails the counter is in ONE OF FOUR STATES this code cannot distinguish: not applied
         * (the estimate still held); applied with the acknowledgement lost (already correct - a retry would double
         * it); partially applied (tokens adjusted, cost not, or one cost rule of several); or the process died and
         * nothing durable says a delta was owed. So NOTHING RETRIES, deliberately, and no bound is claimed: "the
         * estimate stays reserved" is true of the first state only. Detection is the counter and one attributable
         * line a minute - which say that a reconcile failed, never by how much a balance is wrong; a balance is
         * re-derived from the ledger, not from this counter. Recovery needs a durable, idempotent record of the
         * delta: docs/project/design/budget-reconcile-recovery.md (a production blocker until implemented).
         */
        public void reconcile(long actualTokens, BigDecimal actualCost) {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            // Slice S3 (flag): a RELEASE is recorded on the rows here (RELEASED, never a zero-charge settlement; a
            // refused, unknown or already-released reservation is left alone). A SETTLEMENT is NOT recorded here any
            // more: the recorder journals the settled record - with this count's reservation block, see
            // settlementReservation() - and then runs the one delivery transaction (design section 6b: the durable
            // record precedes the transaction it replays). The Redis adjustment below still runs first, as it always
            // has; what it did to each counter is recorded per counter (legacyAdjustment) and lands on the rows as
            // apply_state LEGACY_<outcome>, which no replay may ever re-apply.
            ReservationManifest m = manifest;
            // The RELEASED rows are the release's durable intent (release_pending), written BEFORE the counter moves;
            // the outcome is recorded after it. A store call that fails in between leaves them pending, and the
            // resolver finishes the release through the marker (v1 qualification gate 2 pause drill, 25 September 2026:
            // a bare RELEASED written first was never revisited when the release itself then failed).
            boolean releaseIntent = false;
            if (m != null && manifestIds != null && manifestState == ReservationManifest.Transition.ADMITTED && releasing) {
                try {
                    m.transition(manifestIds, ReservationManifest.Transition.RELEASED, manifestGeneration);
                    manifestState = ReservationManifest.Transition.RELEASED;
                    releaseIntent = true;
                } catch (RuntimeException e) {
                    meters.counter(ERRORS, "stage", "manifest_settle").increment();
                }
            }
            // Slice S4b (pointsman.budget.reconcile.transaction-first): the cost adjustment is NOT run here. The
            // settlement transaction records it as OWED with the operation's identity, and the applier runs it after
            // that transaction committed - the order design 6b requires. The counter holds the estimate until then.
            boolean deferred = m != null && m.enabled() && m.transactionFirst() && !releasing
                    && manifestState == ReservationManifest.Transition.ADMITTED;
            for (TrackedCost c : costs) {
                c.legacyAdjustment = c.reserved ? (deferred ? "DEFERRED" : "NOT_APPLIED") : "NONE";
            }
            try {
                // The token bucket is a separate counter: its failure must not skip the cost step (a throw here used to
                // leave a release or an adjustment unattempted on every cost counter).
                try {
                    RateLimitStrategy tokenBucket = tokenBucket();
                    if (tokenBucket != null) {
                        for (Tracked t : tokens) {
                            if (t.acquisition != null) {
                                tokenBucket.adjust(t.acquisition, actualTokens);
                            }
                        }
                    }
                } catch (RuntimeException e) {
                    meters.counter(ERRORS, "stage", "reconcile_tokens").increment();
                }
                RedisScriptExecutor executor = redis.getIfAvailable();
                // A RELEASE of a marked reservation goes through the marker (exactly once, never clamped); only a missing
                // marker falls back to giving back what this count believes it reserved (v1 qualification Q02.04).
                releaseOutcome = null;
                boolean released = executor != null && !deferred && releasing && reserveMarkerKey != null
                        && releaseByMarker(executor, this);
                if (executor != null && !deferred && !released) {
                    long actualMicros = actualCost == null ? 0 : toMicros(actualCost);
                    boolean allApplied = true;
                    for (TrackedCost c : costs) {
                        if (!c.reserved) continue;
                        if (actualMicros != c.reservedMicros) {
                            c.legacyAdjustment = "UNKNOWN";   // a throw from the call leaves exactly this
                            c.legacyAdjustment = touchCost(executor, c, actualMicros - c.reservedMicros) ? "APPLIED" : "FENCED";
                            allApplied &= "APPLIED".equals(c.legacyAdjustment);
                        } else {
                            c.legacyAdjustment = "APPLIED";   // nothing to adjust: the estimate was the actual
                        }
                    }
                    if (releasing) releaseOutcome = allApplied ? "released_by_estimate" : "release_fenced";
                }
                if (releaseIntent && releaseOutcome != null) {
                    try {
                        m.releaseOutcome(manifestIds, releaseOutcome);
                    } catch (RuntimeException e) {
                        // left pending: the resolver re-runs the marker release (already_released) and records it
                        meters.counter(ERRORS, "stage", "manifest_release_outcome").increment();
                    }
                }
            } catch (Throwable t) {
                meters.counter(ERRORS, "stage", "reconcile").increment();
                String suffix = RECONCILE_LOG.allow("reconcile");
                if (suffix != null) {
                    long reservedMicros = 0;
                    StringBuilder rules = new StringBuilder();
                    for (TrackedCost c : costs) {
                        if (!c.reserved) continue;
                        reservedMicros += c.reservedMicros;
                        rules.append(rules.isEmpty() ? "" : ",").append(c.ruleKey);
                    }
                    log.warn("limit reconcile failed: {} cost rule(s) [{}] reserved {} micros against an actual {} micros "
                                    + "({} tokens); the counter state is UNKNOWN (not applied, applied without acknowledgement, "
                                    + "or partially applied) and is not retried; re-derive the balance from the ledger, not "
                                    + "from this line: {}: {}{}",
                            costs.size(), rules, reservedMicros, actualCost == null ? 0 : toMicros(actualCost),
                            actualTokens, t.getClass().getName(), t.getMessage(), suffix);
                }
            }
        }
    }

    /** One REQUESTS/TOKENS rule counter under reservation. */
    private static final class Tracked {
        final CounterKey ruleKey;
        final Limit limit;
        final String metric;
        final String level;
        final java.util.UUID ruleId;
        final String gateFlag;
        final String degradeTo;
        final long haltMillis;
        /** The refusal-memory coordinates, carried from the counter identity at track() time:
         *  the resolved count_by SCOPE value (null when the counter does not count by scope)
         *  and whether the identity mentions SESSION (the memory key is then per-session). */
        String scopeToken;
        boolean sessionScoped;
        Acquisition acquisition;
        /** Counted by more than one tenant's traffic, so it lives on the fixed {platform} slot
         *  and reserves in its own call (see {@link CounterSlot} and {@link #reserveOnce}). */
        boolean supraTenant;

        Tracked(CounterKey ruleKey, Limit limit, String metric, String level,
                java.util.UUID ruleId, String gateFlag, String degradeTo, long haltMillis) {
            this.ruleKey = ruleKey;
            this.limit = limit;
            this.metric = metric;
            this.level = level;
            this.ruleId = ruleId;
            this.gateFlag = gateFlag;
            this.degradeTo = degradeTo;
            this.haltMillis = haltMillis;
        }
    }

    /** One COST rule counter under reservation: the rule's CURRENT calendar bucket, computed
     *  once at attempt so reserve and reconcile land on the same period a request began in. */
    private static final class TrackedCost {
        final String ruleKey;
        final dev.pointsman.gateway.core.limit.CalendarBucket bucket;
        final String level;
        final long budgetMicros;
        final java.util.UUID ruleId;
        final String gateFlag;
        final String degradeTo;
        final long haltMillis;
        /** Refusal-memory coordinates - the Tracked pair's mirror (see there). */
        String scopeToken;
        boolean sessionScoped;
        long reservedMicros;
        boolean reserved;
        /** Slice S3: what reconcile's Redis adjustment did to this counter (SettlementReservation's vocabulary). */
        String legacyAdjustment = "NONE";
        /** The Tracked pair's mirror - see there. */
        boolean supraTenant;
        /** The hash tag this counter lives on: its trust epoch and counter set share the slot. */
        String tag;
        /** The trusted generation the reservation was made in; settlement adjusts only inside it. */
        long generation;

        TrackedCost(String ruleKey, dev.pointsman.gateway.core.limit.CalendarBucket bucket,
                    String level, long budgetMicros, java.util.UUID ruleId, String gateFlag,
                    String degradeTo, long haltMillis) {
            this.ruleKey = ruleKey;
            this.bucket = bucket;
            this.level = level;
            this.budgetMicros = budgetMicros;
            this.ruleId = ruleId;
            this.gateFlag = gateFlag;
            this.degradeTo = degradeTo;
            this.haltMillis = haltMillis;
        }
    }

    /**
     * The decision for one request: resolve every applicable rule counter and reserve across ALL
     * of them in ONE atomic operation. If any counter lacks room, NONE is reserved and
     * {@link Count#wouldRefuse()} names the one that ran out - the caller refuses on it.
     * NEVER throws; returns an inert count when the engine is off.
     */
    /** Pre-qualifier callers (and RouteSet flows, which resolve to a SET, not a model). */
    public Count attempt(IdentityBundle bundle, ScopePath path,
                         long estimatedTokens, BigDecimal estimatedCost) {
        return attempt(bundle, path, estimatedTokens, estimatedCost, null);
    }

    /**
     * The decision for one request. {@code resolvedModel} is the RESOLVED model id (a Target
     * resolution's answer) - NEVER the requested name: a rule naming a model matches what the
     * request became, so an alias cannot dodge a rule naming its target (the same ruling
     * REQ-S3-11 made for pricing). Null when the request resolved to a route SET rather than a
     * model - there is no single resolved model at decision time, so model-qualified rules do
     * not match (the absent-attribute ruling), and per-arm governance belongs to the ladder.
     */
    public Count attempt(IdentityBundle bundle, ScopePath path,
                         long estimatedTokens, BigDecimal estimatedCost, String resolvedModel) {
        return attempt(bundle, path, estimatedTokens, estimatedCost, resolvedModel, null, null);
    }

    /** The degrade re-entry shape without a session (engine tests); the controller always
     *  passes the session through - a re-entered substitute is still the same session. */
    public Count attempt(IdentityBundle bundle, ScopePath path,
                         long estimatedTokens, BigDecimal estimatedCost, String resolvedModel,
                         java.util.UUID spentDegradeRule) {
        return attempt(bundle, path, estimatedTokens, estimatedCost, resolvedModel,
                spentDegradeRule, null);
    }

    /**
     * The full decision. {@code spentDegradeRule} is the degrade rule whose crossing caused a
     * re-entered attempt: its counter rides as count-only - it counts on (the substitute's
     * spend still accrues to the budget that redirected it), it fires never (the substitution
     * IS its enforcement); any OTHER degrade rule crossing on a re-entry is a SECOND HOP and
     * refuses ({@link Count#degradeExhausted()}). {@code sessionId} is the caller-declared
     * session: a standing halt against it refuses BEFORE any counter is touched (a halted
     * session burns nothing), and a HALT_SESSION rule crossing writes the halt marker.
     */
    public Count attempt(IdentityBundle bundle, ScopePath path,
                         long estimatedTokens, BigDecimal estimatedCost, String resolvedModel,
                         java.util.UUID spentDegradeRule, String sessionId) {
        return attempt(bundle, path, estimatedTokens, estimatedCost, resolvedModel, spentDegradeRule, sessionId, false);
    }

    /** gb1: one price level of a group's descending shared reservation; {@code priceProbe} when a lower level follows. */
    public Count attemptPriceLevel(IdentityBundle bundle, ScopePath path, long estimatedTokens, BigDecimal estimatedCost,
                                   java.util.UUID spentDegradeRule, String sessionId, boolean priceProbe) {
        return attempt(bundle, path, estimatedTokens, estimatedCost, null, spentDegradeRule, sessionId, priceProbe);
    }

    /** Was this count a non-final group price level (gb1)? */
    public static boolean priceProbe(Count count) {
        return count.priceProbe;
    }

    static final String PRICE_LEVEL_REFUSED = "pointsman.budget.group_price_level_refused";

    private Count attempt(IdentityBundle bundle, ScopePath path,
                          long estimatedTokens, BigDecimal estimatedCost, String resolvedModel,
                          java.util.UUID spentDegradeRule, String sessionId, boolean priceProbe) {
        Count count = new Count();
        count.priceProbe = priceProbe;
        count.estimatedTokens = estimatedTokens;
        count.estimatedCost = estimatedCost;
        count.spentDegradeRule = spentDegradeRule;
        try {
            RedisScriptExecutor executor = redis.getIfAvailable();
            if (tokenBucket() == null || executor == null || bundle == null || path == null) {
                return count;
            }
            if (sessionId != null) {
                count.sessionHaltKey = haltKey(bundle, sessionId);
                long remaining = haltRemaining(executor, count.sessionHaltKey);
                if (remaining > 0) {
                    count.wouldRefuse = "session:key";
                    count.retryAfterMillis = remaining;   // the honest hint: when the halt ends
                    meters.counter(WOULD_REFUSE, "metric", "session", "level", "key").increment();
                    return count;
                }
            }
            java.util.UUID tagNode = CounterSlot.tenantTagNode(path);
            for (LimitCounter counter : resolveFor(bundle, path, resolvedModel, sessionId)) {
                if (counter.identity().amount() == LimitAmount.COST) {
                    TrackedCost cost = trackCost(counter, bundle, spentDegradeRule, tagNode);
                    if (cost != null && estimatedCost != null) {
                        count.costs.add(cost);
                    }
                    continue;
                }
                Tracked tracked = track(counter, bundle, spentDegradeRule, tagNode);
                if (tracked == null) {
                    continue;   // an unmappable slot
                }
                if (counter.identity().amount() == LimitAmount.REQUESTS) {
                    count.requests.add(tracked);
                } else {
                    count.tokens.add(tracked);
                }
            }
            count.resolutionComplete = true;   // every applicable counter is known before the store is touched
            // Slice S2 (flag): R1 PREPARE before the reserve script; R3 the outcome after it, before any dispatch.
            ReservationManifest m = manifest;
            if (m != null && m.enabled() && unsupportedUnderManifest(count, "platform_cost_ceiling")) {
                return count;   // refused before anything is reserved: the manifest cannot account for it (S4a, U3)
            }
            java.util.UUID requestId = dev.pointsman.gateway.tenancy.RequestIdentity.current().requestId();
            // Slice S3: a request without an identity has no stable event id for its settlement record to replay
            // under, so it writes no manifest - stated as unsupported (design 9b), never rows nothing can settle.
            if (m != null && m.enabled() && !count.costs.isEmpty() && requestId != null) {
                count.manifestTag = count.costs.get(0).tag;
                count.manifestEntries = manifestEntries(count, estimatedCost);
                try {
                    // fast-refusal v6: bounded from the request's arrival; past it the request is refused UNRECORDED below,
                    // and a write that lands later marks its own rows REFUSED (ManifestPrepareDeadline).
                    ManifestPrepareDeadline bound = prepareDeadline;
                    count.manifestIds = bound == null ? m.prepare(requestId, count.manifestTag, count.manifestEntries)
                            : bound.prepare(m, requestId, count.manifestTag, count.manifestEntries,
                                    dev.pointsman.gateway.observability.RequestCorrelationFilter.ingressNanos(System.nanoTime()));
                } catch (RuntimeException e) {
                    // v1 qualification gate 4 (Q04.12): the rows could not be written - the database, not the
                    // counter store - so nothing is reserved and the verdict is UNRECORDED (503 accounting_unavailable
                    // before any dispatch). This used to fall into the store-error catch below, and the client read
                    // "the counter store is unavailable" during a PostgreSQL outage with the counter store up.
                    count.unrecorded = "manifest_prepare:" + e.getClass().getSimpleName();
                    meters.counter(ERRORS, "stage", "manifest_prepare").increment();
                    String suffix = MANIFEST_LOG.allow("prepare");
                    if (suffix != null) {
                        log.warn("refusing a budget reservation: its manifest rows could not be written ({}: {}); nothing"
                                + " was reserved - the database is the failing dependency, not the counter store{}",
                                e.getClass().getName(), e.getMessage(), suffix);
                    }
                    return count;
                }
                count.manifestRequestId = requestId;
                count.manifestState = ReservationManifest.Transition.PREPARED;
            }
            reserveOnce(executor, count);
            recordReserveOutcome(count);
        } catch (Throwable t) {
            count.storeErrored = true;   // no verdict: rate fails open, budget fails closed on enforcingCostCaps
            meters.counter(ERRORS, "stage", "attempt").increment();
            recordReserveOutcome(count);   // the manifest says UNKNOWN: the reserve may or may not have applied
        }
        return count;
    }

    /**
     * Slice S4a: a cost configuration the manifest does not cover - a supra-tenant (platform ceiling or root-scope)
     * cost counter, or a per-attempt MODEL cost rule - is refused while the manifest is on, at the one chokepoint every
     * reservation passes, rather than served unmanifested: a documented exclusion would leave a hole in the recovery
     * guarantee that a runtime rule change could open silently. A supra-tenant cost counter is refused whether it
     * enforces or only WARNS (v1 qualification Q02.16, 25 September 2026): it lives on another tag, so the request would
     * reserve in two calls under one manifest carrying one tag and one generation, and one reservation marker the second
     * call overwrote - its release named both tags' counters against the tenant's marker and fenced or leaked. The count's verdict becomes UNRECORDED (503
     * accounting_unavailable, before any reservation and any dispatch); the refusal is counted on its own stage and
     * logged once a minute. Returns true when the count was refused.
     */
    private boolean unsupportedUnderManifest(Count count, String what) {
        boolean applies = what.equals("model_cost_rule");
        if (!applies) {
            for (TrackedCost c : count.costs) {
                if (c.supraTenant) {
                    applies = true;
                    break;
                }
            }
        }
        if (!applies) return false;
        count.unrecorded = what + "_unsupported";
        meters.counter(ERRORS, "stage", "manifest_unsupported").increment();
        String suffix = MANIFEST_LOG.allow(what);
        if (suffix != null) {
            log.warn("refusing a request under an enforcing {} while the reservation manifest is on: the manifest does not"
                    + " account for it (design 9b), and an unmanifested reservation would be a hole in the recovery"
                    + " guarantee; remove the rule or turn the manifest off{}", what.replace('_', ' '), suffix);
        }
        return true;
    }

    /**
     * Slice S2: what the reserve ACTUALLY did, recorded on the manifest rows after every reserve - the first attempt,
     * the fresh attempt after a throttle hold - with the generation the reservation was really made in (the transient
     * fence retry may have moved it past the one PREPARE captured). UNKNOWN when the store call threw (the design's
     * ADMISSION_UNKNOWN: resolved by the reserve marker, never assumed); REFUSED when nothing was written (a refusal,
     * a fence, a degrade crossing, a hold); ADMITTED otherwise. Never throws.
     */
    private void recordReserveOutcome(Count count) {
        ReservationManifest m = manifest;
        if (m == null || count.manifestIds == null) return;
        ReservationManifest.Transition to;
        // A store error with no reserve sent (the open breaker rejected it locally) cannot have applied anything: REFUSED,
        // like a reserve that wrote nothing. Recorded UNKNOWN before (v1 qualification gate 4, Q04.01): a 120 s counter
        // pause at 50 RPS left 3,878 such rows for the resolver, stamped generation 0 once the tag's trust could not be
        // read, and each one it reached ended reserve_unresolved:generation_mismatch - operator recovery for nothing.
        if (count.storeErrored && count.reserveSent) to = ReservationManifest.Transition.UNKNOWN;
        else if (count.storeErrored) to = ReservationManifest.Transition.REFUSED;
        else if (count.decided() || count.fenced != null || count.pendingHoldMillis > 0) to = ReservationManifest.Transition.REFUSED;
        else to = ReservationManifest.Transition.ADMITTED;
        // A successful reserve stamps the generation it was made in on the TrackedCost (the transient-fence retry may
        // have moved it past the one PREPARE captured); a reserve that wrote nothing stamps none, and the rows keep
        // the generation PREPARE captured - the trust the request was judged against.
        // For a reserve that wrote nothing the rows record the trust the verdict was judged against: the tag's trusted
        // generation as it stands now (a first reserve activates the tag before its budget verdict), else PREPARE's.
        long reserved = count.costs.isEmpty() ? 0 : count.costs.get(0).generation;
        long generation = reserved > 0 ? reserved
                : trustStore.trusted(count.manifestTag).map(BudgetTrustStore.Trust::generation)
                        .orElse(count.manifestEntries.isEmpty() ? 0L : count.manifestEntries.get(0).generation());
        try {
            m.transition(count.manifestIds, to, generation);
            count.manifestState = to;
            count.manifestGeneration = generation;
        } catch (RuntimeException e) {
            meters.counter(ERRORS, "stage", "manifest_transition").increment();
            count.manifestState = ReservationManifest.Transition.UNKNOWN;
            if (to == ReservationManifest.Transition.ADMITTED) {
                // Slice S3: reserved, and not durably ADMITTED. The verdict becomes UNRECORDED: the budget gate refuses
                // before any dispatch (503 accounting_unavailable), the refund seam gives the reservation back to the
                // counter, and the rows stay PREPARED - evidence recovery resolves, never a manufactured RELEASED.
                count.unrecorded = e.getClass().getSimpleName();
                String suffix = MANIFEST_LOG.allow("admitted");
                if (suffix != null) {
                    log.warn("budget reservation made but not durably ADMITTED on tag {} generation {}: refusing before"
                            + " dispatch and returning the reservation; {} PREPARED row(s) kept for recovery: {}: {}{}",
                            count.manifestTag, generation, count.manifestIds.size(), e.getClass().getName(), e.getMessage(), suffix);
                }
            }
        }
    }

    /** The manifest rows for a count's cost counters, from what is known BEFORE the reserve script runs: the
     *  estimate as the reserved amount, the same as the upper bound until D2's proven bound exists, and the tag's
     *  trusted generation (0 when the tag is not yet trusted - the reserve then refuses and the rows are REFUSED). */
    private List<ReservationManifest.Entry> manifestEntries(Count count, BigDecimal estimatedCost) {
        long micros = estimatedCost == null ? 0 : toMicros(estimatedCost);
        long generation = trustStore.trusted(count.manifestTag).map(BudgetTrustStore.Trust::generation).orElse(0L);
        List<ReservationManifest.Entry> entries = new ArrayList<>(count.costs.size());
        for (TrackedCost c : count.costs) {
            entries.add(new ReservationManifest.Entry(java.util.UUID.randomUUID(), c.ruleKey, c.ruleId, c.bucket.id(),
                    c.bucket.start(), c.bucket.end(), micros, micros, generation));
        }
        return entries;
    }

    /**
     * MOMENT TWO of the two-moment admission model. ADMISSION IS ONE POLICY, EVALUATED AT TWO
     * MOMENTS: moment one ({@link #attempt}) at intake resolves and reserves everything knowable
     * before a model exists - identity, scope path, session; moment two (here), after the
     * strategy picks and again on every ladder hop, resolves the exact complement - every rule
     * that names or buckets by MODEL. Three invariants make the split sound, each pinned:
     * the PARTITION is exact and lives in one discriminator ({@link #touchesModel} - nothing is
     * reserved twice, nothing is missed); the ATTRIBUTE UNIVERSE at moment two is moment one's
     * plus MODEL (both moments build through the one {@code attributesOf} - a moment-two
     * resolution missing an attribute moment one carried silently unbinds composite rules, which
     * is exactly how the session+model gap happened); and both moments share ONE reservation
     * lifecycle (reserve the estimate atomically, reconcile to the truth at every exit).
     * Which arms visit moment two is decided by one value, the gate's {@code admissionModel}:
     * null for groups (every arm visits), the Target's resolved id for direct requests (only
     * ladder hops visit - a fallback arm is still a request to that model).
     *
     * <p>RESERVE, NOT READ (ruled): same single round trip as a read, no check-then-act race, the
     * counters fill through the same write, and a refusal writes nothing (the script is
     * all-or-nothing) - so there is nothing to unwind. A dispatched attempt reconciles its
     * tokens/cost to the truth through {@link Count#reconcile} like every other reservation; the
     * request burn on an attempted arm stands, consistent with admission's own posture.
     *
     * <p>Gate-flag semantics are the engine's own, with two crossings REPORTED AS REFUSALS of
     * this arm rather than held or re-entered: a THROTTLE crossing carries its derived
     * time-to-room as the retry hint but never holds - pausing a group request on one arm's
     * pacing while sibling arms have room inverts the group's purpose (a direct Target request
     * keeps full hold semantics at admission, where its model was present); a DEGRADE crossing
     * likewise eliminates the arm - the ladder's walk over the remaining candidates IS the
     * substitution, richer than the rule's single named target. WARN counts and never gates,
     * exactly as everywhere else.
     */
    public Count attemptForModel(IdentityBundle bundle, ScopePath path, String model,
                                 long estimatedTokens, BigDecimal estimatedCost, String sessionId) {
        Count count = new Count();
        count.estimatedTokens = estimatedTokens;
        count.estimatedCost = estimatedCost;
        try {
            RedisScriptExecutor executor = redis.getIfAvailable();
            if (tokenBucket() == null || executor == null || bundle == null || path == null
                    || model == null) {
                return count;
            }
            // The session rides ONLY for rule matching (a composite applies_when session+model,
            // or count_by session on a model-keyed rule, resolves in neither moment without it:
            // admission had the session but no model, this gate had the model but no session).
            // The session HALT check stays admission's alone - never redone here.
            java.util.UUID tagNode = CounterSlot.tenantTagNode(path);
            for (LimitCounter counter : resolveFor(bundle, path, model, sessionId)) {
                if (!touchesModel(counter)) {
                    continue;   // resolved and reserved at admission - never twice
                }
                if (counter.identity().amount() == LimitAmount.COST) {
                    TrackedCost cost = trackCost(counter, bundle, null, tagNode);
                    if (cost != null && estimatedCost != null) {
                        count.costs.add(cost);
                    }
                    continue;
                }
                Tracked tracked = track(counter, bundle, null, tagNode);
                if (tracked == null) {
                    continue;
                }
                if (counter.identity().amount() == LimitAmount.REQUESTS) {
                    count.requests.add(tracked);
                } else {
                    count.tokens.add(tracked);
                }
            }
            count.resolutionComplete = true;   // every model-touching counter is known before the store is touched
            if (count.requests.isEmpty() && count.tokens.isEmpty() && count.costs.isEmpty()) {
                return count;   // no model-touching rule governs this arm: free
            }
            ReservationManifest m = manifest;
            if (m != null && m.enabled() && count.enforcingCostCaps() > 0) {
                unsupportedUnderManifest(count, "model_cost_rule");   // refused before anything is reserved (S4a, U4)
                return count;
            }
            reserveOnce(executor, count);
            // This gate never holds and never re-enters: a throttle's wait and a degrade's
            // crossing both become refusals OF THIS ARM (see the javadoc's two rulings), with
            // the derived wait surviving as the retry hint.
            if (count.pendingHoldMillis > 0) {
                count.wouldRefuse = count.pendingHoldLabel;
                count.retryAfterMillis = count.pendingHoldMillis;
                count.refusedEntry = count.pendingHoldEntry;
                count.pendingHoldMillis = 0;
                count.pendingHoldLabel = null;
            }
            if (count.pendingDegradeTo != null) {
                count.wouldRefuse = "degrade:model";
                count.pendingDegradeTo = null;
                count.pendingDegradeRuleId = null;
            }
            if (count.wouldRefuse != null) {
                rememberRefusal(count, path, model, sessionId);
            }
        } catch (Throwable t) {
            count.storeErrored = true;   // no verdict: the model gate fails open like every rate limit
            meters.counter(ERRORS, "stage", "attempt_model").increment();
        }
        return count;
    }

    /**
     * THE REFUSAL MEMORY WRITE - moment two teaching the pre-strategy narrowing. Keyed by the
     * refusing counter's own coordinates: its resolved count_by SCOPE value (exact sharing
     * across the rule's subtree) or, when the counter does not count by scope, the refused
     * request's leaf scope (advisory under-exclusion for sibling scopes - the fail-open
     * direction); the session rides only when the counter's identity mentions SESSION. TTL is
     * the refusal's own derived time-to-room capped by the operator staleness bound, or the
     * block default for BLOCK refusals (which derive no wait).
     */
    private void rememberRefusal(Count count, ScopePath path, String model, String sessionId) {
        String scopeToken = null;
        boolean sessionScoped = false;
        if (count.refusedEntry instanceof Tracked t) {
            scopeToken = t.scopeToken;
            sessionScoped = t.sessionScoped;
        } else if (count.refusedEntry instanceof TrackedCost c) {
            scopeToken = c.scopeToken;
            sessionScoped = c.sessionScoped;
        }
        if (scopeToken == null) {
            scopeToken = path.fromTargetToRoot().get(0).id().toString();
        }
        long ttl = count.retryAfterMillis > 0
                ? Math.min(count.retryAfterMillis, props.getRefusalMemoryCapMillis())
                : Math.min(props.getRefusalMemoryBlockTtlMillis(), props.getRefusalMemoryCapMillis());
        refusalMemory.record(ModelRuleRefusalMemory.key(scopeToken, model,
                sessionScoped ? sessionId : null), ttl);
    }

    /** A counter admission could NOT have resolved: its rule names MODEL in applies_when (did not
     *  match a null model) or counts by MODEL (was skipped - no honest bucket existed). */
    private static boolean touchesModel(LimitCounter counter) {
        return counter.identity().appliesWhen().containsKey(dev.pointsman.gateway.core.limit.LimitAttribute.MODEL)
                || counter.identity().countByResolved().containsKey(dev.pointsman.gateway.core.limit.LimitAttribute.MODEL);
    }

    /**
     * SETTLE A PENDING THROTTLE HOLD - called by the controller AFTER it takes the concurrency
     * slot, so the held request is already bounded by the concurrency rung and back-pressure
     * composes; a queue in front of the counters is the obvious-looking alternative and would
     * be a second admission mechanism with a capacity nobody configured. Within the platform
     * bound: hold, then ONE fresh re-attempt of the whole reservation (nothing was reserved
     * while sleeping - the re-attempt decides). Past the bound, or still short after the hold:
     * refuse, with the DERIVED wait as the retry hint. Never a loop. NEVER throws.
     */
    public void settleHold(Count count) {
        long wait = count.pendingHoldMillis;
        if (wait <= 0) {
            return;
        }
        count.pendingHoldMillis = 0;
        count.priceProbe = false;   // gb2: the held re-attempt is the request's final verdict; admission never descends after it
        String label = count.pendingHoldLabel;
        try {
            if (wait > props.getThrottleMaxHoldMillis()) {
                refuseThrottled(count, label, wait);   // the caller learns the REAL number, not the bound
                return;
            }
            String[] parts = label.split(":", 2);
            meters.counter(THROTTLED, "metric", parts[0], "level", parts[1]).increment();
            hold(wait);
            RedisScriptExecutor executor = redis.getIfAvailable();
            if (executor == null) {
                count.storeErrored = true;
                return;
            }
            reserveOnce(executor, count);              // the FRESH attempt - it decides
            if (count.pendingHoldMillis > 0) {         // still short: one hold per request
                long again = count.pendingHoldMillis;
                count.pendingHoldMillis = 0;
                refuseThrottled(count, count.pendingHoldLabel, again);
            }
            recordReserveOutcome(count);               // ADMITTED before any dispatch, or REFUSED again
        } catch (Throwable t) {
            if (t instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            count.storeErrored = true;   // no verdict: rate fails open, budget fails closed via oracle
            meters.counter(ERRORS, "stage", "hold").increment();
            recordReserveOutcome(count);
        }
    }

    /** THE HOLD ITSELF - a bounded sleep on this request's own (virtual) thread, inside the
     *  concurrency slot the caller already occupies. Protected: the room-taken pin overrides
     *  this to steal the refilled room mid-hold and prove the re-attempt decides. */
    protected void hold(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    private void refuseThrottled(Count count, String label, long derivedWaitMillis) {
        count.wouldRefuse = label;
        count.retryAfterMillis = derivedWaitMillis;
        String[] parts = label.split(":", 2);
        meters.counter(WOULD_REFUSE, "metric", parts[0], "level", parts[1]).increment();
    }

    /** ONE script over every counter the request touches: all reserved (with the tightest
     *  remaining per metric returned), or none - refused with the counter that ran out named,
     *  or WAITING with a throttle's derived time-to-room pending. */
    /**
     * THE RESERVE, IN AT MOST TWO CALLS - one per slot, because a multi-key EVAL cannot span
     * slots under Redis Cluster.
     *
     * <h2>Why two, and only two</h2>
     * {@link CounterSlot} tags a counter by whether it is shared across tenants, which puts every
     * counter of a request on one of exactly two slots: the requesting tenant's, and the fixed
     * platform slot. So the split is not per scope (measured at 2.38x the latency, and rejected)
     * but per SLOT, and the second call exists only when a deployment configures a supra-tenant
     * ceiling - which none does by default, since globalRpm, globalTpm and globalBudgetMicros are
     * all null unless set. A deployment that configures none pays exactly what it paid before.
     *
     * <h2>The platform call goes FIRST, deliberately</h2>
     * Ordering decides who absorbs the cost of losing atomicity ACROSS the two calls, and the
     * answer is not symmetric. It buys nothing on the ceiling-refusal path: the single script was
     * already all-or-nothing, so a ceiling refusal has never moved a tenant counter, and an
     * operator sees exactly what they saw before. What ordering decides is where the NEW gap
     * lands - the one call succeeding and the other refusing - and platform-first puts it on the
     * ceiling, which is a deployment-wide safety net, refundable, and nobody's contract.
     * Tenant-first would put it on the customer's contracted limit, which is the one number a
     * tenant can see and dispute.
     *
     * <h2>What the ordering costs, and what is released</h2>
     * The remaining gap is a platform reservation followed by a TENANT refusal. Left alone, the
     * ceiling would count traffic that never proceeded - and since tenant refusals are the common
     * refusal, a rate-limited tenant would burn the deployment's global ceiling with requests it
     * never made. So the platform reservation is RELEASED on that path, through the same capped
     * refund the strategies already expose. The release is best-effort by construction; a lost one
     * leaves a rate ceiling counting high for at most its window (all TTL'd within a minute) and a
     * cost ceiling high until its calendar period rolls, which is why the release runs inside the
     * engine's own catch rather than on a caller.
     *
     * <p>The TIGHTEST-REMAINING fold moves out of the script for the same reason: each call
     * reports the tightest of the counters IT saw, so the header's number is now the minimum
     * across both calls rather than a single script's answer.
     */
    /**
     * The one place a reserve leaves the gateway, so the manifest can tell "may have applied" from "never sent". The open
     * breaker rejects locally (no command is written to any connection); every other failure, and every answer, counts
     * as sent - a timeout may have run on the server (Q02.04).
     */
    private List<Long> sendReserve(RedisScriptExecutor executor, Count count, List<String> keys, String[] argv) {
        try {
            List<Long> result = executor.evalLongs(reserveScript, keys, argv);
            count.reserveSent = true;
            return result;
        } catch (dev.pointsman.gateway.redis.RedisBreaker.RedisBreakerOpenException e) {
            throw e;
        } catch (RuntimeException e) {
            count.reserveSent = true;
            throw e;
        }
    }

    private void reserveOnce(RedisScriptExecutor executor, Count count) {
        int n = count.requests.size() + count.tokens.size() + count.costs.size();
        if (n == 0) {
            return;
        }
        List<Tracked> platformReq = new ArrayList<>(2);
        List<Tracked> platformTok = new ArrayList<>(2);
        List<TrackedCost> platformCost = new ArrayList<>(2);
        List<Tracked> tenantReq = new ArrayList<>(4);
        List<Tracked> tenantTok = new ArrayList<>(4);
        List<TrackedCost> tenantCost = new ArrayList<>(4);
        for (Tracked t : count.requests) {
            (t.supraTenant ? platformReq : tenantReq).add(t);
        }
        for (Tracked t : count.tokens) {
            (t.supraTenant ? platformTok : tenantTok).add(t);
        }
        for (TrackedCost c : count.costs) {
            (c.supraTenant ? platformCost : tenantCost).add(c);
        }
        boolean twoSlots = !(platformReq.isEmpty() && platformTok.isEmpty() && platformCost.isEmpty())
                && !(tenantReq.isEmpty() && tenantTok.isEmpty() && tenantCost.isEmpty());
        if (!twoSlots) {
            // One slot: the shipped shape. Identical to the single call this always made.
            reserveGroup(executor, count, count.requests, count.tokens, count.costs, false);
            return;
        }
        // The ceiling decides first, on its own slot. A refusal here has moved no tenant counter.
        reserveGroup(executor, count, platformReq, platformTok, platformCost, true);
        if (count.decided()) {
            return;
        }
        long[] ceiling = {count.rpmRemaining, count.tpmRemaining, count.budgetRemainingMicros};
        reserveGroup(executor, count, tenantReq, tenantTok, tenantCost, false);
        if (count.decided()) {
            releaseReserved(executor, platformReq, platformTok, platformCost);
            return;
        }
        // The fold the script used to do: the header reports the tightest counter of EITHER call.
        count.rpmRemaining = Math.min(count.rpmRemaining, ceiling[0]);
        count.tpmRemaining = Math.min(count.tpmRemaining, ceiling[1]);
        count.budgetRemainingMicros = Math.min(count.budgetRemainingMicros, ceiling[2]);
    }

    /**
     * Undo a reservation the OTHER call then refused. Requests give back through the token
     * bucket's capped refund (never a bare DECR - the cap is what stops a refund inventing room),
     * tokens reconcile to zero, and cost gives back exactly what it reserved.
     *
     * <p>Review finding 8.9: each entry FORGETS its acquisition once given back, the way the cost
     * entry already cleared {@code reserved}. Left in place, the token acquisition was refunded a
     * second time by the caller's {@link Count#reconcile} - which the throw exits now always run
     * (slice 1, 8.3) - and the ceiling was credited tokens it never reserved. The cap bounds how
     * far a double refund can invent room, but under load the ceiling sits below its cap, and
     * that is exactly when the second refund is real. A re-attempt after a hold reserves afresh
     * and sets the acquisitions again, so clearing them here costs nothing.
     */
    private void releaseReserved(RedisScriptExecutor executor, List<Tracked> requests,
                                 List<Tracked> tokens, List<TrackedCost> costs) {
        try {
            RateLimitStrategy tokenBucket = tokenBucket();
            if (tokenBucket != null) {
                for (Tracked t : requests) {
                    if (t.acquisition != null) {
                        tokenBucket.release(t.acquisition);
                        t.acquisition = null;
                    }
                }
                for (Tracked t : tokens) {
                    if (t.acquisition != null) {
                        tokenBucket.adjust(t.acquisition, 0);
                        t.acquisition = null;
                    }
                }
            }
            for (TrackedCost c : costs) {
                if (c.reserved && c.reservedMicros != 0) {
                    touchCost(executor, c, -c.reservedMicros);
                    c.reserved = false;
                }
            }
        } catch (Throwable t) {
            meters.counter(ERRORS, "stage", "release-ceiling").increment();
        }
    }

    /**
     * ONE slot's reservation - the whole verdict vocabulary, unchanged, over the counters handed
     * to it. Called once for a single-slot request and twice when a ceiling is configured, so
     * there is one implementation of admission rather than a cluster variant of it.
     *
     * @param keepRequestAcquisitions whether an admitted reservation should record the REQUEST
     *                     acquisitions so they can be given back. Only the platform call needs
     *                     them, because it is the only call something can refuse AFTER. The
     *                     single-slot path does not record them, which is exactly what it did
     *                     before this split existed.
     */
    private void reserveGroup(RedisScriptExecutor executor, Count count,
                              List<Tracked> requestsIn, List<Tracked> tokensIn,
                              List<TrackedCost> costsIn, boolean keepRequestAcquisitions) {
        // THE FENCE, durable half: a cost counter reserves only inside the tag's trusted generation.
        // An untrusted tag refuses when any of its cost counters gates; WARN-only cost counters are
        // advisory (D4) and drop out of the call, which still reserves the rate counters (D5).
        String costTag = null;
        BudgetTrustStore.Trust trust = null;
        if (!costsIn.isEmpty()) {
            costTag = costsIn.get(0).tag;
            java.util.Optional<BudgetTrustStore.Trust> trusted = trustStore.trusted(costTag);
            if (trusted.isEmpty()) {
                // Trusted but not yet active (or never seen): activation decides, through its one chokepoint.
                BudgetEpochActivator.Outcome outcome = activator.activate(executor, costTag, List.of());
                if (outcome == BudgetEpochActivator.Outcome.ACTIVE) {
                    trusted = trustStore.trusted(costTag);
                } else if (outcome == BudgetEpochActivator.Outcome.LOST) {
                    trustStore.fence(costTag, trustStore.read(costTag).generation(),
                            BudgetTrustStore.FenceReason.EPOCH_MISSING);
                }
            }
            boolean gating = costsIn.stream().anyMatch(c -> !"0".equals(c.gateFlag));
            if (trusted.isPresent()) {
                trust = trusted.get();
            } else if (gating) {
                refuseFenced(count, costsIn, activatingOrUntrusted(costTag));
                return;
            } else {
                meters.counter("pointsman.budget.fenced_advisory").increment(costsIn.size());
                costsIn = List.of();
            }
        }
        int n = requestsIn.size() + tokensIn.size() + costsIn.size();
        if (n == 0) {
            return;
        }
        long now = clock.millis();
        long estimatedTokens = count.estimatedTokens;
        BigDecimal estimatedCost = count.estimatedCost;
        long costMicros = estimatedCost == null ? 0 : toMicros(estimatedCost);
        List<String> keys = new ArrayList<>(n);
        List<String> labels = new ArrayList<>(n);
        List<Object> entries = new ArrayList<>(n);   // key-ordered Tracked/TrackedCost, for warn reporting
        List<String> args = new ArrayList<>(1 + n * 7);
        args.add(Long.toString(now));
        for (Tracked t : requestsIn) {
            addTokenBucketEntry(keys, labels, entries, args, t, 1);
        }
        for (Tracked t : tokensIn) {
            addTokenBucketEntry(keys, labels, entries, args, t, estimatedTokens);
        }
        for (TrackedCost c : costsIn) {
            keys.add(c.ruleKey);
            labels.add("budget:" + c.level);
            entries.add(c);
            args.add("cost");
            args.add("budget");
            args.add(Long.toString(costMicros));
            args.add(Long.toString(c.budgetMicros));
            args.add("0");
            args.add(Long.toString(Math.max(1, c.bucket.end().toEpochMilli() - now) + BUCKET_GRACE_MILLIS));
            args.add(c.gateFlag);
        }
        if (trust != null) {
            keys.add(epochKey(costTag));
            keys.add(countersKey(costTag));
            args.add(Long.toString(trust.generation()));
            args.add("0");   // durable watermark: durable reservations are phase 2; run_id is the rollback defence
            for (Object entry : entries) {
                args.add(entry instanceof TrackedCost c
                        ? trust.initFor(c.ruleKey, c.bucket.start().toEpochMilli()) : "-");
            }
        }
        // THE RESERVATION MARKER (design 6a, R2; v1 qualification Q02.04): with the manifest on, the tenant slot's fenced
        // call also records what it applied under the request's marker, in the same atomic step, so a reply lost after
        // the script ran is resolvable (ReservationResolver) instead of a hold nobody can give back.
        String markerKey = null;
        ReservationManifest m = manifest;
        if (trust != null && m != null && m.enabled() && count.manifestIds != null && !count.manifestIds.isEmpty()
                && count.manifestRequestId != null && costTag.equals(count.manifestTag)) {
            markerKey = reserveMarkerKey(costTag, count.manifestRequestId);
            keys.add(markerKey);
        }
        if (reserveScript == null) {
            reserveScript = executor.listScript("lua/limit_rule_reserve.lua");
        }
        String[] argv = withMarker(args.toArray(String[]::new), markerKey);
        List<Long> result = sendReserve(executor, count, keys, argv);
        if (alreadyResolved(result, count)) {
            return;
        }
        if (trust != null && isFenced(result)
                && BudgetTrustStore.FenceReason.of(result.get(1)).mayBeTransient()) {
            // A possibly transient result (activation, a generation change elsewhere, or an epoch another replica has
            // just written). A FENCED result guarantees nothing was written, so resolve it and rerun the COMPLETE
            // atomic reservation - generation, run_id, activation and every counter check - exactly once.
            BudgetTrustStore.FenceReason first = BudgetTrustStore.FenceReason.of(result.get(1));
            BudgetTrustStore.Trust resolved = resolveTransient(executor, costTag, trust, first);
            if (resolved != null) {
                if (resolved.generation() != trust.generation()) {
                    trust = resolved;
                    argv = withMarker(fencedArgv(args, entries, trust), markerKey);
                }
                result = sendReserve(executor, count, keys, argv);
                if (alreadyResolved(result, count)) {
                    return;
                }
            }
        }
        if (result == null || result.size() < 4) {
            count.storeErrored = true;   // no verdict: nothing marked reserved, reconcile no-ops
            return;
        }
        if (result.get(0) < 0) {
            // FENCED: nothing was written. An activation still in progress refuses for now and is never recorded as a
            // fence; every other reason is a loss the balance cannot survive, so it fences durably.
            BudgetTrustStore.FenceReason reason = BudgetTrustStore.FenceReason.of(result.get(1));
            if (reason != BudgetTrustStore.FenceReason.ACTIVATING) {
                trustStore.fence(costTag, trust == null ? 0 : trust.generation(), reason);
            }
            count.fenced = reason;
            int index = result.get(2).intValue();
            count.refusedEntry = index >= 1 && index <= entries.size() ? entries.get(index - 1) : null;
            meters.counter("pointsman.budget.fenced_attempts", "reason", reason.wire()).increment();
            return;
        }
        long ranOut = result.get(0);
        if (ranOut != 0) {
            // A refusing HALT_SESSION counter halts the session: the marker persists the
            // refusal against (credential, session) for the rule's duration, and the retry
            // hint tells the caller when it ends. Written only when a session was carried -
            // an unqualified halt rule crossing sessionless traffic is a plain refusal with
            // nothing to halt.
            Object refusedEntry = entries.get((int) (ranOut - 1));
            long haltMillis = refusedEntry instanceof Tracked t ? t.haltMillis
                    : refusedEntry instanceof TrackedCost c ? c.haltMillis : 0;
            // gb2: a price probe defers ONLY a cost counter's crossing - the one a cheaper level can change, and the
            // descent tries that level next. A rate crossing is the request's verdict at every level: it halts here,
            // exactly as attempt() does (gb1 wrote no halt for it, and the session was served once the window refilled).
            boolean deferred = count.priceProbe && refusedEntry instanceof TrackedCost;
            if (haltMillis > 0 && count.sessionHaltKey != null && !deferred) {
                haltSession(executor, count.sessionHaltKey, haltMillis);
                count.retryAfterMillis = haltMillis;
                String[] parts = labels.get((int) (ranOut - 1)).split(":", 2);
                meters.counter(SESSION_HALTED, "metric", parts[0], "level", parts[1]).increment();
            }
        }
        // The tightest remaining per metric, computed in the same atomic pass that decided -
        // -1 (no counter of that metric) maps to MAX, which the header emitters suppress.
        count.rpmRemaining = result.get(1) < 0 ? Long.MAX_VALUE : result.get(1);
        count.tpmRemaining = result.get(2) < 0 ? Long.MAX_VALUE : result.get(2);
        count.budgetRemainingMicros = result.get(3) < 0 ? Long.MAX_VALUE : result.get(3);
        if (ranOut != 0) {
            count.wouldRefuse = labels.get((int) (ranOut - 1));
            count.refusedEntry = entries.get((int) (ranOut - 1));
            String[] parts = count.wouldRefuse.split(":", 2);
            meters.counter(count.priceProbe && count.refusedEntry instanceof TrackedCost ? PRICE_LEVEL_REFUSED : WOULD_REFUSE,
                    "metric", parts[0], "level", parts[1]).increment();
            return;   // all-or-nothing: nothing was reserved, nothing will reconcile
        }
        int degradeIdx = result.size() >= 7 ? result.get(6).intValue() : 0;
        if (degradeIdx > 0) {
            // DEGRADE: a degrade counter crossed; nothing was reserved. First hop: report the
            // rule's named target - the caller re-enters the decision as the substitute.
            // Second hop (this attempt already rode a spent rule): the hop is spent, so refuse
            // rather than serve past a crossed number - the harder consequence, in the bounded
            // edge where the softer one is impossible - and say why.
            Object entry = entries.get(degradeIdx - 1);
            String label = labels.get(degradeIdx - 1);
            if (count.spentDegradeRule != null) {
                count.degradeExhausted = true;
                count.wouldRefuse = label;
                count.refusedEntry = entry;
                String[] parts = label.split(":", 2);
                meters.counter(count.priceProbe && entry instanceof TrackedCost ? PRICE_LEVEL_REFUSED : WOULD_REFUSE,
                        "metric", parts[0], "level", parts[1]).increment();
                return;
            }
            if (entry instanceof Tracked t) {
                count.pendingDegradeTo = t.degradeTo;
                count.pendingDegradeRuleId = t.ruleId;
            } else if (entry instanceof TrackedCost c) {
                count.pendingDegradeTo = c.degradeTo;
                count.pendingDegradeRuleId = c.ruleId;
            }
            count.refusedEntry = entry;   // the model gate's conversion turns this into a refusal
            meters.counter(count.priceProbe && entry instanceof TrackedCost ? PRICE_LEVEL_REFUSED : DEGRADED,
                    "metric", label.split(":", 2)[0],
                    "level", label.split(":", 2)[1]).increment();
            return;
        }
        long waitMillis = result.size() >= 7 ? result.get(4) : 0;
        if (waitMillis > 0) {
            // WAIT: a throttle counter is short. Nothing was reserved - the hold's re-attempt
            // is a FRESH reservation, and it decides (settleHold runs it once the caller holds
            // the concurrency slot).
            count.pendingHoldMillis = waitMillis;
            count.pendingHoldLabel = labels.get(result.get(5).intValue() - 1);
            count.pendingHoldEntry = entries.get(result.get(5).intValue() - 1);
            return;
        }
        for (Tracked t : tokensIn) {
            t.acquisition = Acquisition.acquired(
                    List.of(TokenBucketStrategy.bucketKey(t.ruleKey)), estimatedTokens, t.limit.count(), 0);
        }
        // The request acquisitions exist ONLY so a platform reservation can be given back when
        // the tenant call then refuses. The tenant call never needs them - nothing runs after it
        // that could refuse - so it does not pay for them.
        if (keepRequestAcquisitions) {
            for (Tracked t : requestsIn) {
                t.acquisition = Acquisition.acquired(
                        List.of(TokenBucketStrategy.bucketKey(t.ruleKey)), 1, t.limit.count(), 0);
            }
        }
        for (TrackedCost c : costsIn) {
            c.reservedMicros = costMicros;
            c.reserved = true;
            c.generation = trust.generation();
        }
        if (markerKey != null && !costsIn.isEmpty()) {
            count.reserveMarkerKey = markerKey;
        }
        // elements 8+ name the counting-only counters this ADMITTED request crossed - a warn
        // fires on traffic that proceeded, never on a refusal, a degrade or a hold (a request
        // that did not proceed counts nowhere). A NEGATIVE index is a WARN cost counter a fence
        // made advisory: not applied, so nothing to reconcile.
        for (int j = 7; j < result.size(); j++) {
            int index = result.get(j).intValue();
            if (index < 0) {
                if (entries.get(-index - 1) instanceof TrackedCost skipped) {
                    skipped.reserved = false;
                }
                meters.counter("pointsman.budget.fenced_advisory").increment();
                continue;
            }
            warnCrossed(entries, labels, index);
        }
    }

    private static boolean isFenced(List<Long> result) {
        return result != null && result.size() >= 4 && result.get(0) < 0;
    }

    /**
     * Resolve a possibly transient fenced result, per the design's handling table. Returns the trust to rerun the
     * complete reservation with, or null when this request must not rerun (the result then stands and is recorded).
     * <ul>
     *   <li>GENERATION: a newer generation elsewhere (an attestation) - reload; rerun only if it really is newer.</li>
     *   <li>ACTIVATING: the durable row may already be ACTIVE (step A3 done, A4 not) - the activator completes it.</li>
     *   <li>EPOCH_MISSING: rerun once. This replica cached ACTIVE, and A2 writes the epoch before A3 records ACTIVE,
     *       so an epoch still missing on the rerun is a loss.</li>
     * </ul>
     */
    private BudgetTrustStore.Trust resolveTransient(RedisScriptExecutor executor, String tag,
                                                    BudgetTrustStore.Trust cached, BudgetTrustStore.FenceReason reason) {
        trustStore.invalidate(tag);
        switch (reason) {
            case GENERATION -> {
                BudgetTrustStore.State state = trustStore.read(tag);
                if (!state.trusted() || state.generation() <= cached.generation()) {
                    return null;   // no newer generation: the epoch's generation is a genuine mismatch
                }
                if (activator.activate(executor, tag, List.of()) != BudgetEpochActivator.Outcome.ACTIVE) {
                    return null;
                }
                return trustStore.trusted(tag).orElse(null);
            }
            case ACTIVATING -> {
                BudgetEpochActivator.Outcome outcome = activator.activate(executor, tag, List.of());
                return outcome == BudgetEpochActivator.Outcome.ACTIVE ? trustStore.trusted(tag).orElse(null) : null;
            }
            case EPOCH_MISSING -> {
                return trustStore.trusted(tag).orElse(null);
            }
            default -> {
                return null;
            }
        }
    }

    /** The marker suffix ('rsv', ttl) on a fenced call's ARGV; unchanged when no marker rides the call. */
    private String[] withMarker(String[] argv, String markerKey) {
        if (markerKey == null) {
            return argv;
        }
        String[] out = java.util.Arrays.copyOf(argv, argv.length + 2);
        out[argv.length] = "rsv";
        out[argv.length + 1] = Long.toString(reserveMarkerTtlMillis);
        return out;
    }

    /**
     * The reservation's marker already existed, so the script wrote nothing: a resolver concluded this reservation
     * never applied and tombstoned it (the reserve ran late, after its caller gave up), or it was applied before. Never
     * a fence and never a verdict: the request fails closed exactly as when the store gave no answer.
     */
    private boolean alreadyResolved(List<Long> result, Count count) {
        if (result == null || result.size() < 4 || result.get(0) != RESERVE_RESOLVED) {
            return false;
        }
        count.storeErrored = true;
        meters.counter("pointsman.budget.reservation.already_resolved").increment();
        return true;
    }

    /**
     * Gives a count's reservation back THROUGH ITS MARKER, exactly once (reservation_release.lua). Returns false only
     * when the marker is missing (it expired, or the reserve applied no cost counter) - the caller then gives back what
     * it believes it reserved, as before; true when the marker decided, whatever it decided.
     */
    boolean releaseByMarker(RedisScriptExecutor executor, Count count) {
        List<String> keys = new ArrayList<>();
        String tag = null;
        long generation = 0;
        for (TrackedCost c : count.costs) {
            if (!c.reserved) continue;
            if (tag == null) {
                tag = c.tag;
                generation = c.generation;
                keys.add(count.reserveMarkerKey);
                keys.add(epochKey(tag));
                keys.add(countersKey(tag));
            }
            keys.add(c.ruleKey);
        }
        if (tag == null) {
            count.releaseOutcome = "released";
            return true;   // nothing this count reserved on the marker's tag
        }
        if (releaseScript == null) {
            releaseScript = executor.stringScript("lua/reservation_release.lua");
        }
        String status = executor.evalString(releaseScript, keys, "release", Long.toString(generation), "1");
        meters.counter("pointsman.budget.reservation.release", "status", String.valueOf(status)).increment();
        switch (String.valueOf(status)) {
            case "released", "already_released" -> {
                for (TrackedCost c : count.costs) {
                    if (c.reserved) {
                        c.legacyAdjustment = "APPLIED";
                        c.reserved = false;
                    }
                }
                count.releaseOutcome = "released";
                return true;
            }
            case "marker_missing" -> {
                return false;
            }
            case "epoch_missing", "run_id_mismatch", "generation_mismatch" -> {
                count.releaseOutcome = "release_fenced:" + status;
                // the counter's lifetime or generation moved on: recovery owns the balance, exactly as a fenced touch
                meters.counter("pointsman.budget.fenced_settlements").increment();
                for (TrackedCost c : count.costs) {
                    if (c.reserved) c.legacyAdjustment = "FENCED";
                }
                log.warn("budget release fenced on tag {} generation {} ({}): the reservation is not given back here;"
                        + " recovery owns the balance", tag, generation, status);
                return true;
            }
            default -> {
                // the marker and the counters disagree (or the result would be negative): never clamped, never guessed
                count.releaseOutcome = "release_refused:" + status;
                for (TrackedCost c : count.costs) {
                    if (c.reserved) c.legacyAdjustment = "FENCED";
                }
                trustStore.fence(tag, generation, BudgetTrustStore.FenceReason.RECONCILE_PRESERVED);
                log.warn("budget release REFUSED on tag {} generation {} ({}): the counters disagree with the reservation's"
                        + " marker; nothing was written and the tag is fenced until recovery", tag, generation, status);
                return true;
            }
        }
    }

    /** The fenced ARGV rebuilt for a different trusted generation (its generation and init values change). */
    private static String[] fencedArgv(List<String> args, List<Object> entries, BudgetTrustStore.Trust trust) {
        List<String> rebuilt = new ArrayList<>(args.subList(0, args.size() - entries.size() - 2));
        rebuilt.add(Long.toString(trust.generation()));
        rebuilt.add("0");
        for (Object entry : entries) {
            rebuilt.add(entry instanceof TrackedCost c
                    ? trust.initFor(c.ruleKey, c.bucket.start().toEpochMilli()) : "-");
        }
        return rebuilt.toArray(String[]::new);
    }

    /** Refuse on a tag with no usable trust. Nothing was sent to Redis, so nothing is recorded as a fence here. */
    private void refuseFenced(Count count, List<TrackedCost> costs, BudgetTrustStore.FenceReason reason) {
        count.fenced = reason;
        count.refusedEntry = costs.stream().filter(c -> !"0".equals(c.gateFlag)).findFirst().orElse(null);
        meters.counter("pointsman.budget.fenced_attempts", "reason", reason.wire()).increment();
    }

    /** Why a tag with no usable trust refuses: TRUSTED means an activation this request did not complete (another
     *  replica's, in progress or just finished) - transient, retry; anything else is a tag that is not trusted. */
    private BudgetTrustStore.FenceReason activatingOrUntrusted(String tag) {
        return trustStore.read(tag).trusted()
                ? BudgetTrustStore.FenceReason.ACTIVATING : BudgetTrustStore.FenceReason.UNTRUSTED;
    }

    /** The activator this engine activates through (test seam for the deterministic interleavings). */
    public BudgetEpochActivator activator() {
        return activator;
    }

    /** What WARN emits: a counter and a log line naming the rule, the scope and the number
     *  crossed. NOT a header - the remaining headers report the constraint that will actually
     *  stop the caller, and a warn will not (see the reserve script and the header emitter). */
    private void warnCrossed(List<Object> entries, List<String> labels, int oneBasedIndex) {
        int i = oneBasedIndex - 1;
        String[] parts = labels.get(i).split(":", 2);
        meters.counter(WARNED, "metric", parts[0], "level", parts[1]).increment();
        if (entries.get(i) instanceof Tracked t) {
            log.warn("limit warn: rule {} crossed its number {} ({} at level {}) - counted and "
                    + "admitted, a warn never refuses", t.ruleId, t.limit.count(), t.metric, t.level);
        } else if (entries.get(i) instanceof TrackedCost c) {
            log.warn("limit warn: rule {} crossed its budget {} (at level {}) - counted and "
                    + "admitted, a warn never refuses",
                    c.ruleId, BigDecimal.valueOf(c.budgetMicros, 6), c.level);
        }
    }

    /** One token-bucket entry of the atomic reserve - the same capacity/refill/ttl arithmetic
     *  {@link TokenBucketStrategy#tryAcquire} feeds its single-key script. */
    private static void addTokenBucketEntry(List<String> keys, List<String> labels,
                                            List<Object> entries, List<String> args,
                                            Tracked t, long amount) {
        long capacity = t.limit.count();
        double refillPerMs = (double) capacity / t.limit.windowMillis();
        keys.add(TokenBucketStrategy.bucketKey(t.ruleKey));
        labels.add(t.metric + ":" + t.level);
        entries.add(t);
        args.add("tb");
        args.add(t.metric);
        args.add(Long.toString(amount));
        args.add(Long.toString(capacity));
        args.add(Double.toString(refillPerMs));
        args.add(Long.toString(Math.max(1, (long) Math.ceil(capacity / refillPerMs))));
        args.add(t.gateFlag);
    }

    /** The resolution seam - INSIDE attempt's catch, so the never-affects pin can install a
     *  build of this that throws and prove the catch is load-bearing. The platform ceilings ride
     *  along (empty in the shipped default) and enforce at level {@code global}. The default-key
     *  rules join ONLY for the anonymous bundle - a null key id is the anonymous consumer's
     *  marker; an authenticated key never meets them. */
    protected List<LimitCounter> resolveFor(IdentityBundle bundle, ScopePath path,
                                            String resolvedModel, String sessionId) {
        List<LimitRule> appended = platformCeiling.rules();
        if (bundle.keyId() == null && !defaultKeyCeiling.rules().isEmpty()) {
            List<LimitRule> both = new ArrayList<>(appended.size() + defaultKeyCeiling.rules().size());
            both.addAll(appended);
            both.addAll(defaultKeyCeiling.rules());
            appended = both;
        }
        return LimitResolver.resolve(path, attributesOf(bundle, resolvedModel, sessionId),
                snapshot::rulesAt, appended);
    }

    private Tracked track(LimitCounter counter, IdentityBundle bundle, java.util.UUID spent,
                          java.util.UUID tagNode) {
        LimitAmount amount = counter.identity().amount();
        if (amount != LimitAmount.REQUESTS && amount != LimitAmount.TOKENS) {
            return null;
        }
        String metric = amount == LimitAmount.REQUESTS ? "rpm" : "tpm";
        String level = levelOf(counter, bundle);
        if (level == null) {
            return null;   // an unmappable counting dimension
        }
        long windowMillis = "rpm".equals(metric)
                ? props.getRpmWindowMillis() : props.getTpmWindowMillis();
        Tracked tracked = new Tracked(
                new CounterKey(CounterSlot.tagged(
                                CounterSlot.tagFor(counter.ruleScopeId(), tagNode),
                                KEY_PREFIX + counter.ruleId()),
                        qualifierOf(counter.identity().countByResolved()), CounterKey.UNQUALIFIED),
                new Limit(counter.budget().longValue(), windowMillis),
                metric, level, counter.ruleId(), gateFlagOf(counter, spent), counter.degradeTo(),
                haltMillisOf(counter));
        tracked.scopeToken = counter.identity().countByResolved()
                .get(dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE);
        tracked.sessionScoped = identityMentionsSession(counter);
        tracked.supraTenant = CounterSlot.isSupraTenant(counter.ruleScopeId());
        return tracked;
    }

    /** Whether the counter binds per session (applies_when or count_by) - the refusal-memory
     *  key then carries the session, so a scope-wide rule's entry never becomes per-session
     *  (cardinality) and a session rule's entry never leaks across sessions (correctness). */
    private static boolean identityMentionsSession(LimitCounter counter) {
        return counter.identity().appliesWhen()
                        .containsKey(dev.pointsman.gateway.core.limit.LimitAttribute.SESSION)
                || counter.identity().countByResolved()
                        .containsKey(dev.pointsman.gateway.core.limit.LimitAttribute.SESSION);
    }

    private static long haltMillisOf(LimitCounter counter) {
        return counter.action() == LimitAction.HALT_SESSION
                ? counter.actionDuration().toMillis()   // required at construction, never null
                : 0;
    }

    /** THE LINE between the rungs, drawn once - the script's four-valued channel: BLOCK refuses
     *  at its number, DEGRADE reports that it crossed (the substitute re-enters the decision),
     *  THROTTLE reports its time-to-room, WARN counts and emits. HALT_SESSION rides '1' - at
     *  the script it refuses exactly as a block does; what persists is the MARKER, written by
     *  the engine when the refusing counter carries a halt duration. The SPENT degrade rule -
     *  the one whose crossing caused a re-entered attempt - rides as count-only: it counts on,
     *  it fires never; the substitution is its enforcement. */
    private static String gateFlagOf(LimitCounter counter, java.util.UUID spent) {
        return switch (counter.action()) {
            case BLOCK, HALT_SESSION -> "1";
            case THROTTLE -> "t";
            case DEGRADE -> counter.ruleId().equals(spent) ? "0" : "d";
            case WARN -> "0";
        };
    }

    /** THE HAZARD BOUND HERE: callers CHOOSE their session values, so two unrelated callers can
     *  send the same one - the marker is scoped to the CREDENTIAL, or one caller halting their
     *  session would halt a stranger's. The anonymous consumer is one credential. */
    private static String haltKey(IdentityBundle bundle, String sessionId) {
        return HALT_PREFIX
                + (bundle.keyId() == null ? "anon" : bundle.keyId().toString())
                + ":" + sessionId;
    }

    /** The standing halt against this (credential, session), as REMAINING millis - or zero.
     *  If the marker cannot be read, the halt DOES NOT BITE - deliberately, not an oversight:
     *  a session limit is an ops control inside a credential, never a security boundary, so
     *  its failure posture is open like the rate side's, never closed like the budget's. */
    private long haltRemaining(RedisScriptExecutor executor, String key) {
        try {
            if (haltCheckScript == null) {
                haltCheckScript = executor.longScript("lua/session_halt_check.lua");
            }
            Long remaining = executor.evalLong(haltCheckScript, List.of(key));
            return remaining == null ? 0 : Math.max(0, remaining);
        } catch (Throwable t) {
            meters.counter(ERRORS, "stage", "halt-check").increment();
            return 0;
        }
    }

    /** Persist the halt: a refusal that outlives its request, for exactly the rule's duration.
     *  A write failure leaves the crossing refusal standing and the halt unpersisted - the same
     *  ops-control posture as the check. */
    private void haltSession(RedisScriptExecutor executor, String key, long ttlMillis) {
        try {
            if (haltSetScript == null) {
                haltSetScript = executor.longScript("lua/session_halt_set.lua");
            }
            executor.evalLong(haltSetScript, List.of(key), Long.toString(ttlMillis));
        } catch (Throwable t) {
            meters.counter(ERRORS, "stage", "halt-set").increment();
        }
    }

    /** A COST rule joins only with a CALENDAR window - the only kind projected or synthesized. */
    private TrackedCost trackCost(LimitCounter counter, IdentityBundle bundle, java.util.UUID spent,
                                  java.util.UUID tagNode) {
        dev.pointsman.gateway.core.limit.LimitWindow window = counter.identity().window();
        if (window.kind() != dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR) {
            return null;
        }
        String level = levelOf(counter, bundle);
        if (level == null) {
            return null;
        }
        dev.pointsman.gateway.core.limit.CalendarBucket bucket =
                dev.pointsman.gateway.core.limit.CalendarBucket.of(window, clock.instant());
        String qualifier = qualifierOf(counter.identity().countByResolved());
        String qualifierSegment = CounterKey.UNQUALIFIED.equals(qualifier) ? "" : ":" + qualifier;
        String tag = CounterSlot.tagFor(counter.ruleScopeId(), tagNode);
        TrackedCost tracked = new TrackedCost(
                CounterSlot.tagged(tag,
                        KEY_PREFIX + counter.ruleId() + qualifierSegment + ":" + bucket.id()),
                bucket, level, toMicros(counter.budget()), counter.ruleId(),
                gateFlagOf(counter, spent), counter.degradeTo(), haltMillisOf(counter));
        tracked.scopeToken = counter.identity().countByResolved()
                .get(dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE);
        tracked.sessionScoped = identityMentionsSession(counter);
        tracked.supraTenant = CounterSlot.isSupraTenant(counter.ruleScopeId());
        tracked.tag = tag;
        return tracked;
    }

    /** The tag's trust epoch: a hash of generation, seq and the Redis run_id it was written under. */
    static String epochKey(String tag) {
        return CounterSlot.tagged(tag, "budget:epoch");
    }

    /** The tag's counter set: every cost counter initialized in the epoch's generation. */
    static String countersKey(String tag) {
        return CounterSlot.tagged(tag, "budget:counters");
    }

    private static String levelOf(LimitCounter counter, IdentityBundle bundle) {
        Map<LimitAttribute, String> countBy = counter.identity().countByResolved();
        if (countBy.containsKey(LimitAttribute.SESSION)) {
            return "session";   // most specific: a (credential, session) counter is per-session
        }
        if (countBy.containsKey(LimitAttribute.PRINCIPAL)) {
            return "user";
        }
        if (countBy.containsKey(LimitAttribute.CREDENTIAL)) {
            return "key";
        }
        String scope = countBy.get(LimitAttribute.SCOPE);
        if (scope != null
                && scope.equals(dev.pointsman.gateway.core.limit.PlatformCeiling.PLATFORM_SCOPE.toString())) {
            return "global";
        }
        if (scope != null
                && scope.equals(dev.pointsman.gateway.core.limit.DefaultKeyCeiling.DEFAULT_KEY_SCOPE.toString())) {
            return "key";      // the anonymous consumer IS a key
        }
        if (scope != null && bundle.orgId() != null
                && scope.equals(dev.pointsman.gateway.core.store.Derivation.orgScopeId(bundle.orgId()).toString())) {
            return "org";
        }
        if (scope != null && bundle.appId() != null
                && scope.equals(dev.pointsman.gateway.core.store.Derivation.appScopeId(bundle.appId()).toString())) {
            return "app";
        }
        // Arc D: a scope-counted counter whose scope carries none of the four legacy labels is
        // an AUTHORED tree scope (or the platform root itself) - it is on the resolved path,
        // because the resolver emits counters for path scopes only, so it ENFORCES under the
        // generic label. Returning null here made track() drop the counter silently: a budget
        // set at an authored scope was recorded and never applied - the lying-controls shape,
        // one layer down, and the census's named deep-path blocker.
        //
        // THE LABEL IS THE LEVEL, IN THE SAME VOCABULARY AS THE OTHER SIX. An authored scope on
        // a path is a GROUP by construction (ScopePath admits PLATFORM only at the root and one
        // TENANT directly below it, and both of those are already named above), so "group" is
        // exact, not a guess. The previous label was the literal word "scope", which reached the
        // caller as `X-RateLimit-Scope: scope` and the message "(scope scope)" - a level name
        // interpolated where the template expected one of the chain's four, observed live on a
        // deep-homed key and filed. The header's vocabulary is now the seven level names an
        // operator can grep for: session, user, key, org, app, group, global.
        if (scope != null) {
            return "group";
        }
        return null;
    }

    /** INCRBY the delta on the bucket's key and (re)set its expiry: the period's remaining time
     *  plus grace, recomputed every touch. */
    /** @return false when the settlement was fenced (deliberately not applied), true when it was applied */
    private boolean touchCost(RedisScriptExecutor executor, TrackedCost cost, long deltaMicros) {
        if (costScript == null) {
            costScript = executor.longScript("lua/limit_rule_cost.lua");
        }
        long ttl = Math.max(1, cost.bucket.end().toEpochMilli() - clock.millis()) + BUCKET_GRACE_MILLIS;
        Long balance = executor.evalLong(costScript,
                List.of(cost.ruleKey, epochKey(cost.tag), countersKey(cost.tag)),
                Long.toString(deltaMicros), Long.toString(ttl), Long.toString(cost.generation));
        if (balance != null && balance == -2L) {
            // NEGATIVE: the counter holds less than this delta takes away - spend it should carry is missing. Never
            // clamped (v1 qualification Q02.14): nothing was written and the tag is fenced until recovery.
            meters.counter("pointsman.budget.adjustment_negative").increment();
            trustStore.fence(cost.tag, cost.generation, BudgetTrustStore.FenceReason.RECONCILE_PRESERVED);
            log.warn("budget adjustment REFUSED on tag {} generation {}: {} micros would take {} below zero; nothing"
                    + " written, tag fenced until recovery", cost.tag, cost.generation, deltaMicros, cost.ruleKey);
            return false;
        }
        if (balance != null && balance < 0) {
            // Fenced: the counter is lost, or belongs to another process lifetime or generation. The
            // settlement is not applied - never re-creating a lost counter from its delta - and its effect
            // reaches the counter through recovery (design 4.4, 4.5). The next reservation fences the tag.
            meters.counter("pointsman.budget.fenced_settlements").increment();
            log.warn("budget settlement fenced on tag {} generation {}: {} micros not applied to {}",
                    cost.tag, cost.generation, deltaMicros, cost.ruleKey);
            return false;
        }
        return true;
    }

    /** The rule counters' OWN strategy, explicitly token-bucket: the atomic reserve writes
     *  token-bucket shape whatever the (retired) column strategy was configured to. */
    private RateLimitStrategy tokenBucket() {
        RateLimitStrategyRegistry registry = strategies.getIfAvailable();
        return registry == null ? null : registry.get(TokenBucketStrategy.NAME);
    }

    private static Map<LimitAttribute, String> attributesOf(IdentityBundle bundle,
                                                            String resolvedModel, String sessionId) {
        Map<LimitAttribute, String> attrs = new java.util.LinkedHashMap<>();
        if (bundle.userId() != null) {
            attrs.put(LimitAttribute.PRINCIPAL, bundle.userId().toString());
        }
        if (bundle.keyId() != null) {
            attrs.put(LimitAttribute.CREDENTIAL, bundle.keyId().toString());
        }
        if (resolvedModel != null) {
            attrs.put(LimitAttribute.MODEL, resolvedModel);   // the RESOLVED id, never the requested name
        }
        if (sessionId != null) {
            // caller-declared: absent, session rules do not govern (the absent-attribute ruling)
            attrs.put(LimitAttribute.SESSION, sessionId);
        }
        return attrs;
    }

    /**
     * THE QUALIFIER SLOT, filled deliberately (the keying fix's parked debt): the counter key
     * carries the count_by-RESOLVED values that vary per request, so one rule counting by model
     * (or person, or session) gets one counter PER VALUE rather than one shared key. The rule's
     * own SCOPE is excluded - it is constant per rule and already lives in the rule id. Empty
     * (the unqualified common case) keeps today's key exactly.
     */
    private static String qualifierOf(Map<LimitAttribute, String> countByResolved) {
        StringBuilder q = null;
        for (var entry : new java.util.TreeMap<>(countByResolved).entrySet()) {
            if (entry.getKey() == LimitAttribute.SCOPE) {
                continue;
            }
            if (q == null) {
                q = new StringBuilder();
            } else {
                q.append(',');
            }
            q.append(entry.getKey().wireName()).append('=').append(entry.getValue());
        }
        return q == null ? CounterKey.UNQUALIFIED : q.toString();
    }
}
