package io.illg.gateway.ratelimit;

import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitCounter;
import io.illg.gateway.core.limit.LimitResolver;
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
 * THE ENGINE LEARNS TO COUNT: rule counters increment BESIDE the column counters, in the same
 * store, and their values are compared after each request. NOTHING REFUSES - a rule counter
 * driven past its budget changes no request (acquisition outcomes are deliberately ignored), and
 * a counting failure is counted as error, never propagated (the shadow licence, inherited).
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
 * <h2>The lifecycle matches the columns', or the comparison is meaningless</h2>
 * Requests count ON ATTEMPT (cost one, nothing to reconcile) - before admission's verdict,
 * because the column rpm counter burns attempts and sticks. Tokens RESERVE the estimate only
 * after admission allows (the column reserve is rolled back on a later denial, so a denied
 * request nets zero on both sides) and RECONCILE to the truth at completion through the same
 * strategy {@code adjust} the column path uses. The rule counters run under the ENGINE'S window
 * millis, deliberately: this commit measures counts-the-same, and the rule's own window
 * semantics are the flip's question, not this one's.
 *
 * <h2>What is OWED LATER, noted rather than built</h2>
 * The column path reserves each level atomically and rolls back if a later level denies; a
 * request touching several RULE counters wants ONE atomic operation over all of them. That
 * matters at the flip - a partial reservation could over-admit - and not while nothing enforces.
 * THE FLIP PROMPT INHERITS THIS.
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

    public LimitCountingShadow(LimitRuleSnapshot snapshot, RateLimitProperties props,
                               ObjectProvider<RateLimitStrategyRegistry> strategies,
                               ObjectProvider<RedisScriptExecutor> redis, MeterRegistry meters,
                               java.time.Clock clock) {
        this.snapshot = snapshot;
        this.props = props;
        this.strategies = strategies;
        this.redis = redis;
        this.meters = meters;
        this.clock = clock;
    }

    /** One request's rule-side counting: created at attempt, tokens reserved on admission,
     *  reconciled-and-compared exactly once at completion. INERT when counting is off. */
    public final class Count {
        private final List<Tracked> requests = new ArrayList<>(4);
        private final List<Tracked> tokens = new ArrayList<>(4);
        private final List<TrackedCost> costs = new ArrayList<>(4);
        private final IdentityBundle bundle;
        private final AtomicBoolean done = new AtomicBoolean();

        private Count(IdentityBundle bundle) {
            this.bundle = bundle;
        }

        /** Reserve the estimates - after admission allows, as the column reserves do: the token
         *  estimate on every TOKENS rule counter, the cost estimate on every COST rule counter's
         *  CURRENT calendar bucket. */
        public void reserve(long estimatedTokens, BigDecimal estimatedCost) {
            try {
                RateLimitStrategy strategy = strategy();
                if (strategy != null) {
                    for (Tracked t : tokens) {
                        t.acquisition = strategy.tryAcquire(t.ruleKey, estimatedTokens, t.limit);
                        t.reserved = estimatedTokens;
                    }
                }
                RedisScriptExecutor executor = redis.getIfAvailable();
                if (executor != null && estimatedCost != null && !costs.isEmpty()) {
                    long micros = BudgetDimension.toMicros(estimatedCost);
                    for (TrackedCost c : costs) {
                        touchCost(executor, c, micros);
                        c.reservedMicros = micros;
                        c.reserved = true;
                    }
                }
            } catch (Throwable t) {
                meters.counter(COUNTER, "outcome", "error").increment();
            }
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
                RateLimitStrategy strategy = strategy();
                if (strategy != null) {
                    for (Tracked t : tokens) {
                        if (t.acquisition != null) {
                            strategy.adjust(t.acquisition, actualTokens);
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
        long reservedMicros;
        boolean reserved;

        TrackedCost(String ruleKey, CounterKey columnKey,
                    io.illg.gateway.core.limit.CalendarBucket bucket, String level) {
            this.ruleKey = ruleKey;
            this.columnKey = columnKey;
            this.bucket = bucket;
            this.level = level;
        }
    }

    /**
     * Begin counting for one request: increment every applicable REQUESTS rule counter (cost
     * one, on ATTEMPT - the column rpm semantics) and stage the TOKENS counters for the
     * admission-time reserve. NEVER throws; returns an inert count when counting is off.
     */
    public Count attempt(IdentityBundle bundle, ScopePath path) {
        Count count = new Count(bundle);
        try {
            RateLimitStrategy strategy = strategy();
            if (strategy == null || bundle == null || path == null) {
                return count;
            }
            List<LimitCounter> resolved = resolveFor(bundle, path);
            for (LimitCounter counter : resolved) {
                if (counter.identity().amount() == LimitAmount.COST) {
                    TrackedCost cost = trackCost(counter, bundle);
                    if (cost != null) {
                        count.costs.add(cost);   // staged for the admission-time reserve
                    }
                    continue;
                }
                Tracked tracked = track(counter, bundle);
                if (tracked == null) {
                    continue;   // an unmappable slot
                }
                if (counter.identity().amount() == LimitAmount.REQUESTS) {
                    tracked.acquisition = strategy.tryAcquire(tracked.ruleKey, 1, tracked.limit);
                    count.requests.add(tracked);   // outcome deliberately ignored: NOTHING REFUSES
                } else {
                    count.tokens.add(tracked);
                }
            }
        } catch (Throwable t) {
            meters.counter(COUNTER, "outcome", "error").increment();
        }
        return count;
    }

    /** The resolution seam - INSIDE attempt's catch, so the never-affects pin can install a
     *  build of this that throws and prove the catch is load-bearing. */
    protected List<LimitCounter> resolveFor(IdentityBundle bundle, ScopePath path) {
        return LimitResolver.resolve(path, attributesOf(bundle), snapshot::rulesAt);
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
                bucket, level);
    }

    private static Long columnBudgetOf(String level, IdentityBundle bundle) {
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

    private static Long columnLimitOf(String level, String metric, IdentityBundle bundle) {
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
            case "key" -> "key=" + bundle.keyId();
            case "user" -> "user=" + bundle.userId();
            case "app" -> "app=" + bundle.appId();
            default -> "org=" + bundle.orgId();
        };
    }

    private RateLimitStrategy strategy() {
        RateLimitStrategyRegistry registry = strategies.getIfAvailable();
        return registry == null ? null : registry.get(props.getStrategy());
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
