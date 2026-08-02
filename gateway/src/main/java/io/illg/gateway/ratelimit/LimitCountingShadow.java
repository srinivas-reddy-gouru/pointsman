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
 * <h2>Rolling windows only - requests and tokens, never cost</h2>
 * The REQUESTS and TOKENS rules were projected with rolling one-minute windows, exactly what the
 * engine enforces for rpm/tpm, so their counts should agree EXACTLY and any divergence is a real
 * finding. COST is deliberately not counted here: its rules carry calendar windows the engine
 * does not enforce yet, and counting them now would mix a known divergence into the first clean
 * measurement. Calendar windows are the next commit.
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

    private final LimitRuleSnapshot snapshot;
    private final RateLimitProperties props;
    private final ObjectProvider<RateLimitStrategyRegistry> strategies;
    private final ObjectProvider<RedisScriptExecutor> redis;
    private final MeterRegistry meters;
    private volatile RedisScript<Long> peekScript;

    public LimitCountingShadow(LimitRuleSnapshot snapshot, RateLimitProperties props,
                               ObjectProvider<RateLimitStrategyRegistry> strategies,
                               ObjectProvider<RedisScriptExecutor> redis, MeterRegistry meters) {
        this.snapshot = snapshot;
        this.props = props;
        this.strategies = strategies;
        this.redis = redis;
        this.meters = meters;
    }

    /** One request's rule-side counting: created at attempt, tokens reserved on admission,
     *  reconciled-and-compared exactly once at completion. INERT when counting is off. */
    public final class Count {
        private final List<Tracked> requests = new ArrayList<>(4);
        private final List<Tracked> tokens = new ArrayList<>(4);
        private final IdentityBundle bundle;
        private final AtomicBoolean done = new AtomicBoolean();

        private Count(IdentityBundle bundle) {
            this.bundle = bundle;
        }

        /** Reserve the token estimate on every TOKENS rule counter - after admission allows. */
        public void reserveTokens(long estimatedTokens) {
            try {
                RateLimitStrategy strategy = strategy();
                if (strategy == null) {
                    return;
                }
                for (Tracked t : tokens) {
                    t.acquisition = strategy.tryAcquire(t.ruleKey, estimatedTokens, t.limit);
                    t.reserved = estimatedTokens;
                }
            } catch (Throwable t) {
                meters.counter(COUNTER, "outcome", "error").increment();
            }
        }

        /** Adjust tokens to the truth (as the column reconcile does), then compare values.
         *  Idempotent: several exits may pass the same request out; the first one counts. */
        public void reconcileAndCompare(long actualTokens) {
            if (!done.compareAndSet(false, true)) {
                return;
            }
            try {
                RateLimitStrategy strategy = strategy();
                if (strategy == null || (requests.isEmpty() && tokens.isEmpty())) {
                    return;   // nothing counted -> nothing to compare; existence is the OTHER shadow's job
                }
                for (Tracked t : tokens) {
                    if (t.acquisition != null) {
                        strategy.adjust(t.acquisition, actualTokens);
                    }
                }
                meters.counter(COUNTER, "outcome", compare()).increment();
            } catch (Throwable t) {
                meters.counter(COUNTER, "outcome", "error").increment();
            }
        }

        private String compare() {
            RedisScriptExecutor executor = redis.getIfAvailable();
            if (executor == null || !"token-bucket".equals(props.getStrategy())) {
                return "absent";   // no peek under other strategies - stated, not silent
            }
            boolean divergent = false;
            boolean anyCompared = false;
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
                    meters.counter(DETAIL, "metric", t.metric, "level", t.level).increment();
                    log.warn("[limit-counts] {} {}: rule counter used {} vs column counter used {}",
                            t.level, t.metric, ruleUsed, columnUsed);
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
                Tracked tracked = track(counter, bundle);
                if (tracked == null) {
                    continue;   // COST (calendar windows - next commit) or an unmappable slot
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
