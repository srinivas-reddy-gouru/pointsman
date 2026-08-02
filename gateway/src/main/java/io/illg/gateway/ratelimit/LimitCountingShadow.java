package io.illg.gateway.ratelimit;

import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitCounter;
import io.illg.gateway.core.limit.LimitResolver;
import io.illg.gateway.core.limit.LimitRule;
import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.store.LimitRuleSnapshot;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.redis.RedisScriptExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * THE RULES DECIDE: rule counters increment beside the column counters, and since the flip their
 * verdict IS admission - the controller refuses on {@link Count#wouldRefuse()} (429 for
 * rpm/tpm), and the budget gate refuses on {@link Count#costVerdict()} (402, on the ladder's own
 * path so every side effect of the refusal is unchanged). The column path still computes and is
 * compared; it is deleted next. Where the rules resolved NO counter for a slot the columns
 * enforce - config-derived limits like the default key - the column verdict stands: absence is
 * non-comparability, not disagreement. A counting FAILURE still never propagates (the shadow
 * licence): a throwing rule side yields no verdict and the columns decide, so broken counting
 * degrades to yesterday's behaviour rather than an outage.
 *
 * <h2>Requests and tokens roll; cost counts in CALENDAR buckets - the measured divergence</h2>
 * The REQUESTS and TOKENS rules were projected with rolling one-minute windows, exactly what the
 * engine enforces for rpm/tpm, so their counts agree EXACTLY and any divergence is a real
 * finding. COST rules carry calendar windows ({@link CalendarBucket} computes the period), while
 * the column budget counter tumbles on the engine's one shared epoch-aligned window - so the two
 * are EXPECTED to differ, and the ruling is already made: the rules are right (the stored
 * window setting always meant what the rules encode; the engine was ignoring it - the
 * lying-controls class of fix). A cost divergence is therefore CLASSIFIED, not investigated:
 * {@code kind=window} when the two periods began at different instants (the measurement of what
 * the flip will change), {@code kind=amount} when they began together (a real finding).
 *
 * <h2>Each calendar period is its own key, and it expires</h2>
 * The bucket id is baked into the rule cost key, so every period is a distinct counter - which
 * accumulates forever unless it expires. Every touch (re)sets a TTL of the period's remaining
 * time plus three days' grace: far beyond the seconds-to-minutes a late reconcile arrives in,
 * cheap to hold, and old buckets die on their own.
 *
 * <h2>The namespace cannot collide, by prefix</h2>
 * Every column counter key begins with its metric ({@code rpm:...}, {@code tpm:...},
 * {@code budget:...} - RateLimiter prefixes the metric into every scope id). Rule counter keys
 * begin {@code limitrule:} followed by the rule id - a prefix no column key can produce, so the
 * two populations are disjoint in the shared store by construction.
 *
 * <h2>The lifecycle matches the columns' AT COMPARE TIME, or the comparison is meaningless</h2>
 * Everything reserves at ATTEMPT, inside the one atomic operation: requests cost one (the
 * column rpm semantics - attempts burn and stick), tokens and cost reserve their estimates.
 * That is EARLIER than the column token/cost reserves (which run at admission and in the
 * per-attempt ladder), and the lead is transient by construction: every exit reconciles the
 * rule counters to the same truth the columns settle on - a denied or failed request
 * reconciles to zero exactly as the column rollback does - so by the time compare() reads
 * both sides, the totals have converged. Tokens reconcile through the same strategy
 * {@code adjust} the column path uses. The requests/tokens counters run under the ENGINE'S
 * window millis, deliberately: counts-the-same is the measurement, and the rule's own window
 * semantics arrive with the flip.
 *
 * <h2>All counters, one operation</h2>
 * A request touching several rule counters reserves on ALL of them or on NONE, in one atomic
 * script ({@code limit_rule_reserve.lua}): requests, tokens, and cost together, CHECK-THEN-APPLY
 * so nothing is written until every counter is known to have room - there is no partial state to
 * roll back and no interleaving to defend against. When a counter lacks room the operation
 * reports WHICH one ({@link Count#wouldRefuse()}, plus the {@code would_refuse} meter) and
 * reserves nothing; the caller ignores that answer for now. It is the flip that starts
 * listening. Before this, each counter was reserved separately, so a request could consume room
 * on some and then find none on another - harmless while counters were only compared, a
 * month-sized over-admission once a calendar counter genuinely holds a month of spend.
 *
 * <h2>Key distribution, reported</h2>
 * A multi-key EVAL requires all keys in one hash slot under Redis Cluster, and the counters a
 * request touches belong to DIFFERENT rules - different slots. This store is single-instance BY
 * v0.1 DESIGN (the same decision that keeps circuit-breaker state local), where every key lives
 * together trivially. If clustering ever lands, the grouping is an org-scoped hash tag on every
 * rule counter key (all rules a request touches belong to the request's org hierarchy - revisit
 * beside the flip's global-ceiling decision, which is the one counter that wouldn't).
 *
 * <h2>Cost</h2>
 * This roughly doubles the counter work per request where rules exist: one extra Lua acquire per
 * applicable rule counter, one adjust per token counter at completion, plus the peek reads for
 * the comparison. Measured in the component test (printed there): single-digit microseconds per
 * operation against a local Redis, linear in the counter count.
 */
@Component
public class LimitCountingShadow {

    static final String COUNTER = "illg.shadow.limit_counts";
    static final String DETAIL = "illg.shadow.limit_counts.divergence";
    static final String WOULD_REFUSE = "illg.shadow.limit_counts.would_refuse";
    static final String KEY_PREFIX = "limitrule:";

    private static final Logger log = LoggerFactory.getLogger(LimitCountingShadow.class);

    /** How long a cost bucket outlives its period: generous against late reconciliation
     *  (which arrives in seconds to minutes), cheap to hold. */
    static final long BUCKET_GRACE_MILLIS = 3 * 86_400_000L;

    private final LimitRuleSnapshot snapshot;
    private final RateLimitProperties props;
    private final ObjectProvider<RateLimitStrategyRegistry> strategies;
    private final ObjectProvider<RedisScriptExecutor> redis;
    private final MeterRegistry meters;
    private final java.time.Clock clock;
    private volatile RedisScript<Long> peekScript;
    private volatile RedisScript<Long> costScript;
    private volatile RedisScript<Long> costPeekScript;
    @SuppressWarnings("rawtypes")
    private volatile RedisScript<java.util.List> reserveScript;

    private final PlatformCeilingRules platformCeiling;
    private final DefaultKeyCeilingRules defaultKeyCeiling;

    public LimitCountingShadow(LimitRuleSnapshot snapshot, RateLimitProperties props,
                               ObjectProvider<RateLimitStrategyRegistry> strategies,
                               ObjectProvider<RedisScriptExecutor> redis, MeterRegistry meters,
                               java.time.Clock clock, PlatformCeilingRules platformCeiling,
                               DefaultKeyCeilingRules defaultKeyCeiling) {
        this.snapshot = snapshot;
        this.props = props;
        this.strategies = strategies;
        this.redis = redis;
        this.meters = meters;
        this.clock = clock;
        this.platformCeiling = platformCeiling;
        this.defaultKeyCeiling = defaultKeyCeiling;
    }

    /** One request's rule-side counting: everything reserved atomically at attempt,
     *  reconciled-and-compared exactly once at completion. INERT when counting is off. */
    public final class Count {
        private final List<Tracked> requests = new ArrayList<>(4);
        private final List<Tracked> tokens = new ArrayList<>(4);
        private final List<TrackedCost> costs = new ArrayList<>(4);
        private final IdentityBundle bundle;
        private final AtomicBoolean done = new AtomicBoolean();
        private String wouldRefuse;
        private long rpmRemaining = Long.MAX_VALUE;
        private long tpmRemaining = Long.MAX_VALUE;
        private long budgetRemainingMicros = Long.MAX_VALUE;

        private Count(IdentityBundle bundle) {
            this.bundle = bundle;
        }

        /** The tightest post-reserve requests remaining across the rule counters, or
         *  {@link Long#MAX_VALUE} when no rule spoke for the metric (the emitters suppress it,
         *  and the caller falls back to the column value until the columns are gone). */
        public long rpmRemaining() {
            return rpmRemaining;
        }

        /** The tightest post-reserve tokens remaining - MAX_VALUE when no rule spoke. */
        public long tpmRemaining() {
            return tpmRemaining;
        }

        /** The tightest budget remaining as money, or empty when no cost rule spoke. Mid-period
         *  this is the TRUTHFUL number: what is left of the calendar period, not of the
         *  engine's tumbling day. */
        public java.util.Optional<BigDecimal> budgetRemaining() {
            return budgetRemainingMicros == Long.MAX_VALUE
                    ? java.util.Optional.empty()
                    : java.util.Optional.of(BigDecimal.valueOf(budgetRemainingMicros, 6));
        }

        /** The counter the atomic reservation reported as out of room ({@code metric:level}), or
         *  null when everything reserved. THE FLIP LISTENS: this is now the admission decision
         *  for every slot the rules cover. */
        public String wouldRefuse() {
            return wouldRefuse;
        }

        /** Whether the rules RESOLVED a counter for this (dimension, scope) slot. Where they did
         *  not - config-derived limits like the default key, which project no rows - the column
         *  verdict STANDS: absence is non-comparability, not disagreement. */
        public boolean coversRate(String dimension, String scope) {
            for (Tracked t : requests) {
                if (t.metric.equals(dimension) && t.level.equals(scope)) {
                    return true;
                }
            }
            for (Tracked t : tokens) {
                if (t.metric.equals(dimension) && t.level.equals(scope)) {
                    return true;
                }
            }
            return false;
        }

        /** The rule side's cost decision for the budget gate: UNSPOKEN when no cost rule
         *  resolved (the column gate decides, as before), REFUSE when the atomic reservation ran
         *  out, ADMIT when it reserved. */
        public RuleCostVerdict costVerdict() {
            if (costs.isEmpty()) {
                return RuleCostVerdict.UNSPOKEN;
            }
            return wouldRefuse != null ? RuleCostVerdict.REFUSE : RuleCostVerdict.ADMIT;
        }

        /** Adjust tokens and cost to the truth (as the column reconcile does), then compare
         *  values. Idempotent: several exits may pass the same request out; the first counts. */
        public void reconcileAndCompare(long actualTokens, BigDecimal actualCost) {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            try {
                if (requests.isEmpty() && tokens.isEmpty() && costs.isEmpty()) {
                    return;   // nothing counted -> nothing to compare; existence is the OTHER shadow's job
                }
                // Reconciliation stays PER-COUNTER, a decision: it only ever reduces a
                // reservation toward the truth, so a partial reconcile cannot over-admit -
                // atomicity buys nothing here that it doesn't already have. Adjusts go through
                // token-bucket EXPLICITLY (the shape the atomic reserve wrote), never the
                // configured column strategy.
                RateLimitStrategy tokenBucket = tokenBucket();
                if (tokenBucket != null) {
                    for (Tracked t : tokens) {
                        if (t.acquisition != null) {
                            tokenBucket.adjust(t.acquisition, actualTokens);
                        }
                    }
                }
                RedisScriptExecutor executor = redis.getIfAvailable();
                if (executor != null) {
                    long actualMicros = actualCost == null ? 0 : BudgetDimension.toMicros(actualCost);
                    for (TrackedCost c : costs) {
                        if (c.reserved && actualMicros != c.reservedMicros) {
                            touchCost(executor, c, actualMicros - c.reservedMicros);
                        }
                    }
                }
                meters.counter(COUNTER, "outcome", compare()).increment();
            } catch (Throwable t) {
                meters.counter(COUNTER, "outcome", "error").increment();
            }
        }

        private String compare() {
            RedisScriptExecutor executor = redis.getIfAvailable();
            if (executor == null) {
                return "absent";
            }
            boolean divergent = false;
            boolean anyCompared = false;
            if ("token-bucket".equals(props.getStrategy())) {   // no token peek under other strategies - stated
                for (Tracked t : allTracked()) {
                    Long ruleTokens = peek(executor, TokenBucketStrategy.bucketKey(t.ruleKey));
                    Long columnTokens = peek(executor, TokenBucketStrategy.bucketKey(t.columnKey));
                    if (ruleTokens == null || ruleTokens < 0 || columnTokens == null || columnTokens < 0) {
                        continue;   // one side has no bucket yet - absence, not divergence
                    }
                    anyCompared = true;
                    long ruleUsed = t.limit.count() - ruleTokens;
                    long columnUsed = t.columnLimit - columnTokens;
                    if (ruleUsed != columnUsed) {
                        divergent = true;
                        meters.counter(DETAIL, "metric", t.metric, "level", t.level, "kind", "amount")
                                .increment();
                        log.warn("[limit-counts] {} {}: rule counter used {} vs column counter used {}",
                                t.level, t.metric, ruleUsed, columnUsed);
                    }
                }
            }
            // Cost compares regardless of the configured strategy: the column budget counter is
            // ALWAYS fixed-window (cumulative spend), so both sides are plain-string micros.
            long windowMillis = props.getBudgetWindowMillis();
            long engineWindow = clock.millis() / windowMillis;
            for (TrackedCost c : costs) {
                Long ruleMicros = peekCost(executor, c.ruleKey);
                Long columnMicros = peekCost(executor,
                        FixedWindowStrategy.windowKey(c.columnKey, engineWindow));
                if (ruleMicros == null || ruleMicros < 0 || columnMicros == null || columnMicros < 0) {
                    continue;   // one side has no bucket yet - absence, not divergence
                }
                anyCompared = true;
                if (ruleMicros.longValue() != columnMicros.longValue()) {
                    divergent = true;
                    // The classification: totals differing while both periods began at the same
                    // instant is a real amount finding; differing across DIFFERENT period spans
                    // is the named calendar-vs-tumbling divergence - the flip's measurement.
                    boolean sameStart = c.bucket.start().toEpochMilli() == engineWindow * windowMillis;
                    String kind = sameStart ? "amount" : "window";
                    meters.counter(DETAIL, "metric", "budget", "level", c.level, "kind", kind)
                            .increment();
                    log.warn("[limit-counts] {} budget ({}): rule counter {} micros in calendar "
                                    + "bucket {} [{} .. {}) vs column counter {} micros in tumbling "
                                    + "window [{} .. {})",
                            c.level, kind, ruleMicros, c.bucket.id(), c.bucket.start(), c.bucket.end(),
                            columnMicros, java.time.Instant.ofEpochMilli(engineWindow * windowMillis),
                            java.time.Instant.ofEpochMilli((engineWindow + 1) * windowMillis));
                }
            }
            return !anyCompared ? "absent" : divergent ? "diverge" : "agree";
        }

        private List<Tracked> allTracked() {
            List<Tracked> all = new ArrayList<>(requests.size() + tokens.size());
            all.addAll(requests);
            all.addAll(tokens);
            return all;
        }
    }

    /** One rule counter under count, with the column counter it must agree with. */
    private static final class Tracked {
        final CounterKey ruleKey;
        final CounterKey columnKey;
        final Limit limit;
        final long columnLimit;
        final String metric;
        final String level;
        Acquisition acquisition;
        long reserved;

        Tracked(CounterKey ruleKey, CounterKey columnKey, Limit limit, long columnLimit,
                String metric, String level) {
            this.ruleKey = ruleKey;
            this.columnKey = columnKey;
            this.limit = limit;
            this.columnLimit = columnLimit;
            this.metric = metric;
            this.level = level;
        }
    }

    /** One COST rule counter under count: the rule's CURRENT calendar bucket (computed once, at
     *  attempt - reserve and reconcile land on the same period a request began in), with the
     *  column budget counter it is compared against. */
    private static final class TrackedCost {
        final String ruleKey;
        final CounterKey columnKey;
        final io.illg.gateway.core.limit.CalendarBucket bucket;
        final String level;
        final long budgetMicros;
        long reservedMicros;
        boolean reserved;

        TrackedCost(String ruleKey, CounterKey columnKey,
                    io.illg.gateway.core.limit.CalendarBucket bucket, String level,
                    long budgetMicros) {
            this.ruleKey = ruleKey;
            this.columnKey = columnKey;
            this.bucket = bucket;
            this.level = level;
            this.budgetMicros = budgetMicros;
        }
    }

    /**
     * Begin counting for one request: resolve every applicable rule counter and reserve across
     * ALL of them in ONE atomic operation - requests (cost one, on ATTEMPT - the column rpm
     * semantics), the token estimate, and the cost estimate's calendar bucket, all or nothing.
     * If any counter lacks room, NONE is reserved and {@link Count#wouldRefuse()} names the one
     * that ran out; the request proceeds regardless (NOTHING REFUSES - the columns decide).
     * NEVER throws; returns an inert count when counting is off.
     */
    public Count attempt(IdentityBundle bundle, ScopePath path,
                         long estimatedTokens, BigDecimal estimatedCost) {
        Count count = new Count(bundle);
        try {
            RedisScriptExecutor executor = redis.getIfAvailable();
            if (tokenBucket() == null || executor == null || bundle == null || path == null) {
                return count;
            }
            List<LimitCounter> resolved = resolveFor(bundle, path);
            for (LimitCounter counter : resolved) {
                if (counter.identity().amount() == LimitAmount.COST) {
                    TrackedCost cost = trackCost(counter, bundle);
                    if (cost != null && estimatedCost != null) {
                        count.costs.add(cost);
                    }
                    continue;
                }
                Tracked tracked = track(counter, bundle);
                if (tracked == null) {
                    continue;   // an unmappable slot
                }
                if (counter.identity().amount() == LimitAmount.REQUESTS) {
                    count.requests.add(tracked);
                } else {
                    count.tokens.add(tracked);
                }
            }
            reserveAtomically(executor, count, estimatedTokens, estimatedCost);
        } catch (Throwable t) {
            meters.counter(COUNTER, "outcome", "error").increment();
        }
        return count;
    }

    /** ONE script over every counter the request touches: all reserved, or none and the first
     *  that ran out named. Outcome deliberately unused by the caller: NOTHING REFUSES. */
    private void reserveAtomically(RedisScriptExecutor executor, Count count,
                                   long estimatedTokens, BigDecimal estimatedCost) {
        int n = count.requests.size() + count.tokens.size() + count.costs.size();
        if (n == 0) {
            return;
        }
        long now = clock.millis();
        long costMicros = estimatedCost == null ? 0 : BudgetDimension.toMicros(estimatedCost);
        List<String> keys = new ArrayList<>(n);
        List<String> labels = new ArrayList<>(n);
        List<String> args = new ArrayList<>(1 + n * 6);
        args.add(Long.toString(now));
        for (Tracked t : count.requests) {
            addTokenBucketEntry(keys, labels, args, t, 1);
        }
        for (Tracked t : count.tokens) {
            addTokenBucketEntry(keys, labels, args, t, estimatedTokens);
        }
        for (TrackedCost c : count.costs) {
            keys.add(c.ruleKey);
            labels.add("budget:" + c.level);
            args.add("cost");
            args.add("budget");
            args.add(Long.toString(costMicros));
            args.add(Long.toString(c.budgetMicros));
            args.add("0");
            args.add(Long.toString(Math.max(1, c.bucket.end().toEpochMilli() - now) + BUCKET_GRACE_MILLIS));
        }
        if (reserveScript == null) {
            reserveScript = executor.listScript("lua/limit_rule_reserve.lua");
        }
        List<Long> result = executor.evalLongs(reserveScript, keys, args.toArray(String[]::new));
        if (result == null || result.size() < 4) {
            return;   // no verdict (script result lost): nothing marked reserved, reconcile no-ops
        }
        long ranOut = result.get(0);
        // THE HEADERS TELL THE TRUTH: the tightest remaining per metric, computed in the same
        // atomic pass that decided - -1 (no counter of that metric) maps to MAX, the
        // "unlimited or not computed" the header emitters already suppress.
        count.rpmRemaining = result.get(1) < 0 ? Long.MAX_VALUE : result.get(1);
        count.tpmRemaining = result.get(2) < 0 ? Long.MAX_VALUE : result.get(2);
        count.budgetRemainingMicros = result.get(3) < 0 ? Long.MAX_VALUE : result.get(3);
        if (ranOut != 0) {
            count.wouldRefuse = labels.get((int) (ranOut - 1));
            String[] parts = count.wouldRefuse.split(":", 2);
            meters.counter(WOULD_REFUSE, "metric", parts[0], "level", parts[1]).increment();
            return;   // all-or-nothing: nothing was reserved, nothing will reconcile
        }
        for (Tracked t : count.requests) {
            t.acquisition = Acquisition.acquired(
                    List.of(TokenBucketStrategy.bucketKey(t.ruleKey)), 1, t.limit.count(), 0);
        }
        for (Tracked t : count.tokens) {
            t.acquisition = Acquisition.acquired(
                    List.of(TokenBucketStrategy.bucketKey(t.ruleKey)), estimatedTokens, t.limit.count(), 0);
            t.reserved = estimatedTokens;
        }
        for (TrackedCost c : count.costs) {
            c.reservedMicros = costMicros;
            c.reserved = true;
        }
    }

    /** One token-bucket entry of the atomic reserve - the same capacity/refill/ttl arithmetic
     *  {@link TokenBucketStrategy#tryAcquire} feeds its single-key script. */
    private static void addTokenBucketEntry(List<String> keys, List<String> labels,
                                            List<String> args, Tracked t, long amount) {
        long capacity = t.limit.count();
        double refillPerMs = (double) capacity / t.limit.windowMillis();
        keys.add(TokenBucketStrategy.bucketKey(t.ruleKey));
        labels.add(t.metric + ":" + t.level);
        args.add("tb");
        args.add(t.metric);
        args.add(Long.toString(amount));
        args.add(Long.toString(capacity));
        args.add(Double.toString(refillPerMs));
        args.add(Long.toString(Math.max(1, (long) Math.ceil(capacity / refillPerMs))));
    }

    /** The resolution seam - INSIDE attempt's catch, so the never-affects pin can install a
     *  build of this that throws and prove the catch is load-bearing. The platform ceilings ride
     *  along (empty in the shipped default) and are counted and ENFORCED at level {@code global}
     *  since the flip. The default-key rules join ONLY for the anonymous bundle - a null key id
     *  is the anonymous consumer's marker (the one bundle built without a credential, by
     *  {@code SecurityConfig.anonIdentity}); an authenticated key never meets them. */
    protected List<LimitCounter> resolveFor(IdentityBundle bundle, ScopePath path) {
        List<LimitRule> appended = platformCeiling.rules();
        if (bundle.keyId() == null && !defaultKeyCeiling.rules().isEmpty()) {
            List<LimitRule> both = new ArrayList<>(appended.size() + defaultKeyCeiling.rules().size());
            both.addAll(appended);
            both.addAll(defaultKeyCeiling.rules());
            appended = both;
        }
        return LimitResolver.resolve(path, attributesOf(bundle), snapshot::rulesAt, appended);
    }

    private Tracked track(LimitCounter counter, IdentityBundle bundle) {
        LimitAmount amount = counter.identity().amount();
        if (amount != LimitAmount.REQUESTS && amount != LimitAmount.TOKENS) {
            return null;
        }
        String metric = amount == LimitAmount.REQUESTS ? "rpm" : "tpm";
        String level = levelOf(counter, bundle);
        Long columnLimit = columnLimitOf(level, metric, bundle);
        if (level == null || columnLimit == null) {
            return null;   // no corresponding column counter: existence gaps are the other shadow's
        }
        String columnScope = metric + ":" + columnScopeOf(level, bundle);
        long windowMillis = "rpm".equals(metric)
                ? props.getRpmWindowMillis() : props.getTpmWindowMillis();
        return new Tracked(
                new CounterKey(KEY_PREFIX + counter.ruleId(), CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED),
                new CounterKey(columnScope, CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED),
                new Limit(counter.budget().longValue(), windowMillis),
                columnLimit, metric, level);
    }

    /** A COST rule joins the count only with a CALENDAR window (the only kind projected) and a
     *  corresponding column budget cap to compare against. */
    private TrackedCost trackCost(LimitCounter counter, IdentityBundle bundle) {
        io.illg.gateway.core.limit.LimitWindow window = counter.identity().window();
        if (window.kind() != io.illg.gateway.core.limit.LimitWindow.Kind.CALENDAR) {
            return null;
        }
        String level = levelOf(counter, bundle);
        if (level == null || columnBudgetOf(level, bundle) == null) {
            return null;   // no corresponding column counter: existence gaps are the other shadow's
        }
        io.illg.gateway.core.limit.CalendarBucket bucket =
                io.illg.gateway.core.limit.CalendarBucket.of(window, clock.instant());
        return new TrackedCost(
                KEY_PREFIX + counter.ruleId() + ":" + bucket.id(),
                new CounterKey("budget:" + columnScopeOf(level, bundle),
                        CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED),
                bucket, level, BudgetDimension.toMicros(counter.budget()));
    }

    private Long columnBudgetOf(String level, IdentityBundle bundle) {
        if ("global".equals(level)) {
            Long micros = props.getGlobalBudgetMicros();   // the property is ALREADY micros
            return micros == null || micros <= 0 ? null : micros;
        }
        IdentityBundle.Limits limits = switch (level) {
            case "key" -> bundle.keyLimits();
            case "user" -> bundle.userLimits();
            case "app" -> bundle.appLimits();
            case "org" -> bundle.orgLimits();
            default -> null;
        };
        return limits == null ? null : BudgetDimension.BUDGET_MICROS.apply(limits);
    }

    /** INCRBY the delta on the bucket's key and (re)set its expiry: the period's remaining time
     *  plus grace, recomputed every touch. */
    private void touchCost(RedisScriptExecutor executor, TrackedCost cost, long deltaMicros) {
        if (costScript == null) {
            costScript = executor.longScript("lua/limit_rule_cost.lua");
        }
        long ttl = Math.max(1, cost.bucket.end().toEpochMilli() - clock.millis()) + BUCKET_GRACE_MILLIS;
        executor.evalLong(costScript, List.of(cost.ruleKey),
                Long.toString(deltaMicros), Long.toString(ttl));
    }

    private Long peekCost(RedisScriptExecutor executor, String key) {
        if (costPeekScript == null) {
            costPeekScript = executor.longScript("lua/limit_rule_cost_peek.lua");
        }
        return executor.evalLong(costPeekScript, List.of(key));
    }

    private static String levelOf(LimitCounter counter, IdentityBundle bundle) {
        Map<LimitAttribute, String> countBy = counter.identity().countByResolved();
        if (countBy.containsKey(LimitAttribute.PRINCIPAL)) {
            return "user";
        }
        if (countBy.containsKey(LimitAttribute.CREDENTIAL)) {
            return "key";
        }
        String scope = countBy.get(LimitAttribute.SCOPE);
        if (scope != null
                && scope.equals(io.illg.gateway.core.limit.PlatformCeiling.PLATFORM_SCOPE.toString())) {
            return "global";   // THE FLIP: the platform ceiling is counted and enforced, not skipped
        }
        if (scope != null
                && scope.equals(io.illg.gateway.core.limit.DefaultKeyCeiling.DEFAULT_KEY_SCOPE.toString())) {
            return "key";      // the anonymous consumer IS a key - its column counters live at key=anon
        }
        if (scope != null && bundle.orgId() != null
                && scope.equals(io.illg.gateway.core.store.Derivation.orgScopeId(bundle.orgId()).toString())) {
            return "org";
        }
        if (scope != null && bundle.appId() != null
                && scope.equals(io.illg.gateway.core.store.Derivation.appScopeId(bundle.appId()).toString())) {
            return "app";
        }
        return null;
    }

    private Long columnLimitOf(String level, String metric, IdentityBundle bundle) {
        if ("global".equals(level)) {
            Long value = "rpm".equals(metric) ? props.getGlobalRpm() : props.getGlobalTpm();
            return value == null || value <= 0 ? null : value;
        }
        IdentityBundle.Limits limits = switch (level) {
            case "key" -> bundle.keyLimits();
            case "user" -> bundle.userLimits();
            case "app" -> bundle.appLimits();
            case "org" -> bundle.orgLimits();
            default -> null;
        };
        if (limits == null) {
            return null;
        }
        Integer value = "rpm".equals(metric) ? limits.rpm() : limits.tpm();
        return value == null || value <= 0 ? null : value.longValue();
    }

    private static String columnScopeOf(String level, IdentityBundle bundle) {
        return switch (level) {
            case "global" -> "global";                 // the engine's own global counter key
            // a null key id is the anonymous consumer - the engine's own spelling (RateLimiter)
            case "key" -> bundle.keyId() != null ? "key=" + bundle.keyId() : "key=anon";
            case "user" -> "user=" + bundle.userId();
            case "app" -> "app=" + bundle.appId();
            default -> "org=" + bundle.orgId();
        };
    }

    /** The rule counters' OWN strategy, explicitly token-bucket: the atomic reserve writes
     *  token-bucket shape whatever the column strategy is configured to, so adjusts must too. */
    private RateLimitStrategy tokenBucket() {
        RateLimitStrategyRegistry registry = strategies.getIfAvailable();
        return registry == null ? null : registry.get(TokenBucketStrategy.NAME);
    }

    private Long peek(RedisScriptExecutor executor, String bucketKey) {
        if (peekScript == null) {
            peekScript = executor.longScript("lua/limit_rule_peek.lua");
        }
        return executor.evalLong(peekScript, List.of(bucketKey));
    }

    private static Map<LimitAttribute, String> attributesOf(IdentityBundle bundle) {
        Map<LimitAttribute, String> attrs = new java.util.LinkedHashMap<>();
        if (bundle.userId() != null) {
            attrs.put(LimitAttribute.PRINCIPAL, bundle.userId().toString());
        }
        if (bundle.keyId() != null) {
            attrs.put(LimitAttribute.CREDENTIAL, bundle.keyId().toString());
        }
        return attrs;
    }
}
