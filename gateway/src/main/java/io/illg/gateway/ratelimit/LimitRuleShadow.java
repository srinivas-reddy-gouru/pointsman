package io.illg.gateway.ratelimit;

import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitCounter;
import io.illg.gateway.core.limit.LimitResolver;
import io.illg.gateway.core.limit.LimitWindow;
import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.store.Derivation;
import io.illg.gateway.core.store.LimitRuleSnapshot;
import io.illg.gateway.identity.IdentityBundle;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The limits shadow: rule-based resolution computed BESIDE column-based admission, compared, and
 * counted. THE COLUMNS STILL DECIDE - nothing this class says changes any request, and a shadow
 * that throws is counted, never propagated (the authorization shadow's licence, inherited).
 *
 * <h2>The comparison is a SET, not a boolean</h2>
 * The column path yields one counter per level per metric; the rule path yields counters with
 * identities and budgets. The honest measure is whether the SAME counters exist with the SAME
 * budgets, and the useful report says WHICH differed: the aggregate
 * {@code illg.shadow.limits{outcome}} counts agree / disagree / not_comparable / error per
 * request, and {@code illg.shadow.limits.disagreement{metric,level,kind}} names each differing
 * counter (kind: missing_rule | missing_column | budget | window | global_ceiling). Values ride
 * a WARN log, not a tag - budgets are unbounded and meters must stay bounded.
 *
 * <h2>The outcome taxonomy, exactly as ruled</h2>
 * AGREE = same counters, same budgets (windows deliberately OUTSIDE the criterion - see below).
 * DISAGREE = a counter on one side only, or budgets that differ; each is named in the detail
 * meter. NOT_COMPARABLE = the rule side produced nothing at all (no path, or the snapshot holds
 * no rules for this credential) while the column side expects counters - absent data, kept apart
 * so it cannot drown the signal. Both sides empty is AGREE: the empty set equals the empty set,
 * and a limitless credential is genuine agreement, not absent data.
 *
 * <h2>The two divergences known in advance, named rather than discovered</h2>
 * <b>Budget windows differ by construction:</b> the projection wrote CALENDAR windows from the
 * stored column; the engine enforces one global tumbling window and ignores it (V31 says so in
 * place). A budget counter agreeing in budget but differing in window therefore counts kind=
 * window in the detail meter WITHOUT flipping the request to disagree - distinguishing it in
 * the count is what keeps the expected divergence from hiding a real one. The same distinction
 * covers rpm/tpm when an operator moves the engine window off one minute.
 * <b>The engine-global ceiling has no rule:</b> global rpm/tpm/budget come from configuration,
 * not rows, so a configured ceiling yields a column-side counter with nothing corresponding.
 * That is a hole the flip cannot proceed over, so it is counted under its own kind
 * (global_ceiling) - visible in every report, never quietly excluded. In the shipped default
 * all three ceilings are null and the hole is closed. ({@code PlatformCeiling} now synthesizes
 * the rule-side counterpart, but THIS comparison deliberately keeps classifying the hole until
 * the flip re-classifies it - re-wiring the set comparison is the flip's step, not a side
 * effect of synthesis existing.)
 *
 * <h2>Cost</h2>
 * Pure memory per request: one snapshot map lookup per path level (at most three), the fold over
 * the rules found, and a comparison over at most a dozen (level, metric) slots. No I/O, no
 * allocation beyond the two small maps - microseconds, alongside a request that does network
 * calls measured in seconds.
 */
@Component
public class LimitRuleShadow {

    static final String COUNTER = "illg.shadow.limits";
    static final String DETAIL = "illg.shadow.limits.disagreement";

    private static final Logger log = LoggerFactory.getLogger(LimitRuleShadow.class);

    private final LimitRuleSnapshot snapshot;
    private final RateLimitProperties props;
    private final MeterRegistry meters;

    public LimitRuleShadow(LimitRuleSnapshot snapshot, RateLimitProperties props, MeterRegistry meters) {
        this.snapshot = snapshot;
        this.props = props;
        this.meters = meters;
    }

    /** NEVER throws: a shadow that can break the request it observes is not a shadow. */
    public void observe(IdentityBundle bundle, ScopePath path) {
        try {
            meters.counter(COUNTER, "outcome", compare(bundle, path)).increment();
        } catch (Throwable t) {
            meters.counter(COUNTER, "outcome", "error").increment();
        }
    }

    /** The comparison seam - the never-affects pin installs a build of this that throws. */
    protected String compare(IdentityBundle bundle, ScopePath path) {
        Map<Slot, BigDecimal> columns = columnCounters(bundle);
        if (path == null) {
            return columns.isEmpty() ? "agree" : "not_comparable";
        }
        List<LimitCounter> ruleSide = LimitResolver.resolve(path, attributesOf(bundle), snapshot::rulesAt);
        if (ruleSide.isEmpty()) {
            return columns.isEmpty() ? "agree" : "not_comparable";
        }

        Map<Slot, LimitCounter> rules = new LinkedHashMap<>();
        for (LimitCounter counter : ruleSide) {
            Slot slot = slotOf(counter, bundle);
            if (slot != null) {
                rules.put(slot, counter);
            }
        }

        boolean disagree = false;
        for (Map.Entry<Slot, BigDecimal> column : columns.entrySet()) {
            Slot slot = column.getKey();
            LimitCounter rule = rules.remove(slot);
            if (rule == null) {
                String kind = "global".equals(slot.level()) ? "global_ceiling" : "missing_rule";
                disagree = true;
                detail(slot, kind);
                log.warn("[limits-shadow] {} {}: column side {} has NO rule counterpart",
                        slot.level(), slot.metric(), column.getValue());
                continue;
            }
            if (column.getValue().compareTo(rule.budget()) != 0) {
                disagree = true;
                detail(slot, "budget");
                log.warn("[limits-shadow] {} {}: budgets differ - column {} vs rule {}",
                        slot.level(), slot.metric(), column.getValue(), rule.budget());
            }
            if (!windowsMatch(slot, rule)) {
                // the NAMED divergence: recorded distinctly, never flips the outcome
                detail(slot, "window");
            }
        }
        for (Slot orphan : rules.keySet()) {
            disagree = true;
            detail(orphan, "missing_column");
            log.warn("[limits-shadow] {} {}: rule side has a counter with NO column counterpart",
                    orphan.level(), orphan.metric());
        }
        return disagree ? "disagree" : "agree";
    }

    // ── the column side: one counter per level per metric, exactly as the engine builds them ──

    private record Slot(String level, String metric) { }

    private Map<Slot, BigDecimal> columnCounters(IdentityBundle bundle) {
        Map<Slot, BigDecimal> out = new LinkedHashMap<>();
        if (bundle != null) {
            addLevel(out, "key", bundle.keyLimits());
            if (bundle.userId() != null) {
                addLevel(out, "user", bundle.userLimits());
            }
            if (bundle.appId() != null) {
                addLevel(out, "app", bundle.appLimits());
            }
            if (bundle.orgId() != null) {
                addLevel(out, "org", bundle.orgLimits());
            }
        }
        addPositive(out, "global", "rpm", props.getGlobalRpm() == null ? null
                : BigDecimal.valueOf(props.getGlobalRpm()));
        addPositive(out, "global", "tpm", props.getGlobalTpm() == null ? null
                : BigDecimal.valueOf(props.getGlobalTpm()));
        addPositive(out, "global", "budget", props.getGlobalBudgetMicros() == null ? null
                : BigDecimal.valueOf(props.getGlobalBudgetMicros(), 6));
        return out;
    }

    private static void addLevel(Map<Slot, BigDecimal> out, String level, IdentityBundle.Limits limits) {
        if (limits == null) {
            return;
        }
        addPositive(out, level, "rpm", limits.rpm() == null ? null : BigDecimal.valueOf(limits.rpm()));
        addPositive(out, level, "tpm", limits.tpm() == null ? null : BigDecimal.valueOf(limits.tpm()));
        addPositive(out, level, "budget", limits.budget());
    }

    private static void addPositive(Map<Slot, BigDecimal> out, String level, String metric, BigDecimal value) {
        if (value != null && value.signum() > 0) {
            out.put(new Slot(level, metric), value.setScale(6));
        }
    }

    // ── mapping a rule counter back to the column side's (level, metric) vocabulary ──

    private static final Map<LimitAmount, String> METRIC = new EnumMap<>(Map.of(
            LimitAmount.REQUESTS, "rpm", LimitAmount.TOKENS, "tpm", LimitAmount.COST, "budget"));

    private static Slot slotOf(LimitCounter counter, IdentityBundle bundle) {
        String metric = METRIC.get(counter.identity().amount());
        if (metric == null) {
            return null;   // an amount the column world has no slot for (input/output tokens): unmappable
        }
        Map<LimitAttribute, String> countBy = counter.identity().countByResolved();
        String principal = countBy.get(LimitAttribute.PRINCIPAL);
        if (principal != null) {
            return new Slot("user", metric);
        }
        String credential = countBy.get(LimitAttribute.CREDENTIAL);
        if (credential != null) {
            return new Slot("key", metric);
        }
        String scope = countBy.get(LimitAttribute.SCOPE);
        if (scope != null && bundle != null) {
            if (bundle.orgId() != null && scope.equals(Derivation.orgScopeId(bundle.orgId()).toString())) {
                return new Slot("org", metric);
            }
            if (bundle.appId() != null && scope.equals(Derivation.appScopeId(bundle.appId()).toString())) {
                return new Slot("app", metric);
            }
        }
        return new Slot("unmapped", metric);
    }

    private boolean windowsMatch(Slot slot, LimitCounter rule) {
        LimitWindow window = rule.identity().window();
        if ("budget".equals(slot.metric())) {
            // the engine's budget window is ONE GLOBAL TUMBLING window; the rule's is calendar.
            // They match only in the impossible case - recorded so the divergence stays visible.
            return false;
        }
        // rpm/tpm: the engine window is props-driven milliseconds; the rule says ROLLING 1 MINUTE
        long engineMillis = "rpm".equals(slot.metric())
                ? props.getRpmWindowMillis() : props.getTpmWindowMillis();
        return window.kind() == LimitWindow.Kind.ROLLING
                && window.unit() == LimitWindow.Unit.MINUTE
                && window.count() == 1
                && engineMillis == 60_000L;
    }

    private static Map<LimitAttribute, String> attributesOf(IdentityBundle bundle) {
        Map<LimitAttribute, String> attrs = new LinkedHashMap<>();
        if (bundle == null) {
            return attrs;
        }
        if (bundle.userId() != null) {
            attrs.put(LimitAttribute.PRINCIPAL, bundle.userId().toString());
        }
        UUID keyId = bundle.keyId();
        if (keyId != null) {
            attrs.put(LimitAttribute.CREDENTIAL, keyId.toString());
        }
        return attrs;
    }

    private void detail(Slot slot, String kind) {
        meters.counter(DETAIL, "metric", slot.metric(), "level", slot.level(), "kind", kind)
                .increment();
    }
}
