package dev.pointsman.gateway.core.limit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The default-key synthesis pins - the platform ceiling's discipline applied to the anonymous
 * consumer's configuration-derived caps: existence tracks configuration by construction, the
 * mapping is exact per metric, and an unfaithful budget mapping refuses startup naming the
 * property.
 */
class DefaultKeyCeilingTest {

    private static final long DAY = 86_400_000L;

    @Test
    @DisplayName("each synthesized limit exists when its property is configured and not when it is not")
    void existenceTracksConfiguration() {
        assertThat(DefaultKeyCeiling.rulesFrom(null, null, null, DAY)).isEmpty();

        assertThat(DefaultKeyCeiling.rulesFrom(600, null, null, DAY))
                .singleElement().satisfies(r -> assertThat(r.amount()).isEqualTo(LimitAmount.REQUESTS));
        assertThat(DefaultKeyCeiling.rulesFrom(null, 9_000, null, DAY))
                .singleElement().satisfies(r -> assertThat(r.amount()).isEqualTo(LimitAmount.TOKENS));
        assertThat(DefaultKeyCeiling.rulesFrom(null, null, new BigDecimal("0.25"), DAY))
                .singleElement().satisfies(r -> assertThat(r.amount()).isEqualTo(LimitAmount.COST));

        assertThat(DefaultKeyCeiling.rulesFrom(600, 9_000, new BigDecimal("0.25"), DAY)).hasSize(3);
        assertThat(DefaultKeyCeiling.rulesFrom(0, -1, BigDecimal.ZERO, DAY))
                .as("non-positive is not configured - the engine's own reading").isEmpty();
    }

    @Test
    @DisplayName("the mapping is exact, per metric - and every rule counts by the fixed default-key identity")
    void mappingIsExactAndIdentityIsFixed() {
        List<LimitRule> rules = DefaultKeyCeiling.rulesFrom(600, 9_000, new BigDecimal("0.25"), DAY);

        for (LimitRule r : rules) {
            assertThat(r.scopeId())
                    .as("one shared anonymous consumer: one fixed identity, one counter each")
                    .isEqualTo(DefaultKeyCeiling.DEFAULT_KEY_SCOPE);
        }
        assertThat(ruleOf(rules, LimitAmount.REQUESTS).window())
                .isEqualTo(new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null));
        assertThat(ruleOf(rules, LimitAmount.TOKENS).window())
                .isEqualTo(new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null));
        assertThat(ruleOf(rules, LimitAmount.COST).window())
                .as("the measured equivalence: the engine's tumbling day IS this window")
                .isEqualTo(new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.DAY,
                        new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, null)));
        assertThat(ruleOf(rules, LimitAmount.COST).budget())
                .isEqualTo(new BigDecimal("0.250000"));
    }

    @Test
    @DisplayName("a default-key budget under a non-day window refuses startup, naming the property")
    void nonDayBudgetWindowRefusesStartup() {
        assertThatThrownBy(() -> DefaultKeyCeiling.rulesFrom(null, null, new BigDecimal("0.25"), 3_600_000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pointsman.auth.default-key.budget-usd")
                .hasMessageContaining("pointsman.ratelimit.budget-window-millis");

        assertThatCode(() -> DefaultKeyCeiling.rulesFrom(600, null, null, 3_600_000L))
                .as("no budget configured: the window is the engine's own business")
                .doesNotThrowAnyException();
    }

    private static LimitRule ruleOf(List<LimitRule> rules, LimitAmount amount) {
        return rules.stream().filter(r -> r.amount() == amount).findFirst().orElseThrow();
    }
}
