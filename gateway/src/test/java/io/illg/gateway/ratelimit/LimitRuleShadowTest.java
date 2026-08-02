package io.illg.gateway.ratelimit;

import io.illg.gateway.core.limit.LimitAction;
import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitRule;
import io.illg.gateway.core.limit.LimitWindow;
import io.illg.gateway.core.limit.CalendarAnchor;
import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.shadow.ScopePathShadow;
import io.illg.gateway.core.store.Derivation;
import io.illg.gateway.core.store.LimitRuleSnapshot;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import io.illg.gateway.identity.TestBundles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The limits shadow's taxonomy: the comparison is a SET, not a boolean - agree / disagree /
 * not_comparable per request, with every differing counter NAMED in the detail meter (metric,
 * level, kind). The two known divergences are classified as such rather than discovered: a
 * budget's calendar-vs-tumbling window counts kind=window WITHOUT flipping the outcome, and a
 * configured engine-global ceiling with no rule counts kind=global_ceiling - the hole the flip
 * cannot proceed over, visible in every report.
 */
class LimitRuleShadowTest {

    private final UUID orgId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final ScopePath orgPath = ScopePathShadow.derive(null, orgId).path();

    private final LimitRuleSnapshot snapshot = mock(LimitRuleSnapshot.class);
    private final RateLimitProperties props = new RateLimitProperties();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private LimitRuleShadow shadow() {
        return new LimitRuleShadow(snapshot, props, meters, new PlatformCeilingRules(props));
    }

    private IdentityBundle orgBundle(Limits orgLimits) {
        return TestBundles.bundle(UUID.randomUUID(), true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, orgLimits, List.of());
    }

    private LimitRule orgRule(String kind, LimitAmount amount, String budget, LimitWindow window) {
        return new LimitRule(Derivation.limitRuleId("org", kind, orgId), orgScope,
                Map.of(), List.of(), amount, new BigDecimal(budget), window,
                LimitAction.BLOCK, LimitAttribute.SCOPE, null);
    }

    private static LimitWindow rollingMinute() {
        return new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null);
    }

    private static LimitWindow calendarMonth() {
        return new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
                new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, 1));
    }

    private double outcome(String outcome) {
        var c = meters.find(LimitRuleShadow.COUNTER).tag("outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    private double detail(String metric, String level, String kind) {
        var c = meters.find(LimitRuleShadow.DETAIL)
                .tag("metric", metric).tag("level", level).tag("kind", kind).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @DisplayName("corresponding counters AGREE - and the budget's calendar-vs-tumbling window counts as window, never as disagreement")
    void agreementWithTheKnownWindowDivergenceClassified() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100", rollingMinute()),
                orgRule("budget", LimitAmount.COST, "300.5", calendarMonth())));

        shadow().observe(orgBundle(new Limits(100, null, new BigDecimal("300.5"), null)), orgPath);

        assertThat(outcome("agree")).isEqualTo(1);
        assertThat(outcome("disagree")).isZero();
        assertThat(detail("budget", "org", "window"))
                .as("the NAMED divergence: calendar rule vs global tumbling engine - counted "
                        + "distinctly so the expected difference cannot hide a real one")
                .isEqualTo(1);
        assertThat(detail("budget", "org", "budget")).isZero();
    }

    @Test
    @DisplayName("a counter on the COLUMN side only is a disagreement naming missing_rule at its slot")
    void columnWithoutRuleIsNamed() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100", rollingMinute())));

        shadow().observe(orgBundle(new Limits(100, 50_000, null, null)), orgPath);

        assertThat(outcome("disagree")).isEqualTo(1);
        assertThat(detail("tpm", "org", "missing_rule")).isEqualTo(1);
    }

    @Test
    @DisplayName("a counter on the RULE side only is a disagreement naming missing_column at its slot")
    void ruleWithoutColumnIsNamed() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100", rollingMinute()),
                orgRule("budget", LimitAmount.COST, "42", calendarMonth())));

        shadow().observe(orgBundle(new Limits(100, null, null, null)), orgPath);

        assertThat(outcome("disagree")).isEqualTo(1);
        assertThat(detail("budget", "org", "missing_column")).isEqualTo(1);
    }

    @Test
    @DisplayName("a BUDGET difference is counted as budget - distinct from window, distinct from missing")
    void budgetDifferenceIsItsOwnKind() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "200", rollingMinute())));

        shadow().observe(orgBundle(new Limits(100, null, null, null)), orgPath);

        assertThat(outcome("disagree")).isEqualTo(1);
        assertThat(detail("rpm", "org", "budget")).isEqualTo(1);
        assertThat(detail("rpm", "org", "window")).isZero();
    }

    @Test
    @DisplayName("a credential the rule side cannot resolve is NOT_COMPARABLE, never a disagreement - and both-empty is agreement")
    void absentDataStaysDistinguishable() {
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of());

        shadow().observe(orgBundle(new Limits(100, null, null, null)), orgPath);
        assertThat(outcome("not_comparable"))
                .as("columns expect counters, the snapshot holds nothing: absent data").isEqualTo(1);
        assertThat(outcome("disagree")).isZero();

        shadow().observe(orgBundle(new Limits(100, null, null, null)), null);
        assertThat(outcome("not_comparable")).as("no path is the other absent-data shape").isEqualTo(2);

        shadow().observe(orgBundle(Limits.NONE), orgPath);
        assertThat(outcome("agree"))
                .as("both sides empty: the empty set equals the empty set - genuine agreement, "
                        + "not absent data")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("RE-CLASSIFIED at the flip: a configured ceiling MATCHES its synthesized platform rule - the named hole is closed")
    void globalCeilingMatchesItsSynthesizedRule() {
        props.setGlobalRpm(500L);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(
                orgRule("rpm", LimitAmount.REQUESTS, "100", rollingMinute())));

        shadow().observe(orgBundle(new Limits(100, null, null, null)), orgPath);

        assertThat(outcome("agree"))
                .as("the column's global slot finds the platform rule: same budget, same window - "
                        + "closed by construction, from one source of configuration")
                .isEqualTo(1);
        assertThat(outcome("disagree")).isZero();
        assertThat(detail("rpm", "global", "global_ceiling"))
                .as("the kind is GONE: column-with-no-rule-counterpart is no longer true")
                .isZero();
        assertThat(detail("rpm", "global", "missing_rule")).isZero();
    }

    @Test
    @DisplayName("a comparison that throws is COUNTED as error, never propagated")
    void aThrowingComparisonIsCountedNotPropagated() {
        LimitRuleShadow broken = new LimitRuleShadow(snapshot, props, meters, new PlatformCeilingRules(props)) {
            @Override protected String compare(IdentityBundle bundle, ScopePath path) {
                throw new IllegalStateException("deliberately broken comparison");
            }
        };

        assertThatCode(() -> broken.observe(orgBundle(Limits.NONE), orgPath))
                .doesNotThrowAnyException();
        assertThat(outcome("error")).isEqualTo(1);
    }
}
