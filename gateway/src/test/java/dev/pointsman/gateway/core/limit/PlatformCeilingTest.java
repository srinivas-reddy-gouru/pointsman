package dev.pointsman.gateway.core.limit;

import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The platform ceiling pins: existence tracks configuration by construction (each ceiling's rule
 * exists exactly when its property does), the window mapping is EXACTLY what the ruling states,
 * an unfaithful budget mapping refuses startup naming the property, and the platform level
 * appends once above every path as the SAME counter regardless of tenant.
 */
class PlatformCeilingTest {

    private static final long DAY = 86_400_000L;

    @Test
    @DisplayName("the rule exists when the property is configured and not when it is not - each of the three ceilings")
    void existenceTracksConfiguration() {
        assertThat(PlatformCeiling.rulesFrom(null, null, null, DAY))
                .as("nothing configured: no rules, nothing else").isEmpty();

        assertThat(PlatformCeiling.rulesFrom(500L, null, null, DAY))
                .singleElement().satisfies(r -> assertThat(r.amount()).isEqualTo(LimitAmount.REQUESTS));
        assertThat(PlatformCeiling.rulesFrom(null, 9_000L, null, DAY))
                .singleElement().satisfies(r -> assertThat(r.amount()).isEqualTo(LimitAmount.TOKENS));
        assertThat(PlatformCeiling.rulesFrom(null, null, 25_000_000L, DAY))
                .singleElement().satisfies(r -> assertThat(r.amount()).isEqualTo(LimitAmount.COST));

        assertThat(PlatformCeiling.rulesFrom(500L, 9_000L, 25_000_000L, DAY)).hasSize(3);
        // the engine's own reading: non-positive is not configured
        assertThat(PlatformCeiling.rulesFrom(0L, -1L, 0L, DAY)).isEmpty();
    }

    @Test
    @DisplayName("the window mapping is exact, per metric: rpm/tpm roll by the minute; the budget ceiling is a CALENDAR day at midnight UTC")
    void windowMappingIsExactlyTheRuling() {
        List<LimitRule> rules = PlatformCeiling.rulesFrom(500L, 9_000L, 25_000_000L, DAY);

        LimitWindow rpm = ruleOf(rules, LimitAmount.REQUESTS).window();
        LimitWindow tpm = ruleOf(rules, LimitAmount.TOKENS).window();
        for (LimitWindow w : List.of(rpm, tpm)) {
            assertThat(w).as("the projection's own mapping for the rate metrics")
                    .isEqualTo(new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null));
        }

        LimitRule budget = ruleOf(rules, LimitAmount.COST);
        assertThat(budget.window())
                .as("the measured equivalence: the epoch-aligned tumbling day IS the calendar "
                        + "day anchored at midnight UTC - exact, not approximate")
                .isEqualTo(new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.DAY,
                        new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, null)));
        assertThat(budget.budget())
                .as("micros to units, exactly, at the stored scale")
                .isEqualTo(new BigDecimal("25.000000"));
    }

    @Test
    @DisplayName("a budget window that is not a day refuses startup, naming the property - and without a budget ceiling it does not")
    void nonDayBudgetWindowRefusesStartup() {
        assertThatThrownBy(() -> PlatformCeiling.rulesFrom(null, null, 25_000_000L, 3_600_000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pointsman.ratelimit.global-budget-micros")
                .hasMessageContaining("pointsman.ratelimit.budget-window-millis");

        // no budget ceiling: the window is the engine's own business, and the other ceilings
        // still synthesize
        assertThatCode(() -> PlatformCeiling.rulesFrom(500L, null, null, 3_600_000L))
                .doesNotThrowAnyException();
        assertThat(PlatformCeiling.rulesFrom(500L, null, null, 3_600_000L)).hasSize(1);
    }

    @Test
    @DisplayName("the platform level appends once, above every path - the SAME counter regardless of which tenant the request came from")
    void platformLevelIsTheSameCounterForEveryTenant() {
        List<LimitRule> platform = PlatformCeiling.rulesFrom(500L, null, null, DAY);
        UUID root = UUID.randomUUID();
        ScopePath tenantA = new ScopePath(List.of(
                new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.TENANT),
                new ScopeRef(root, ScopeRef.Kind.PLATFORM)));
        ScopePath tenantB = new ScopePath(List.of(
                new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.TENANT),
                new ScopeRef(root, ScopeRef.Kind.PLATFORM)));

        List<LimitCounter> a = LimitResolver.resolve(tenantA, Map.of(), s -> List.of(), platform);
        List<LimitCounter> b = LimitResolver.resolve(tenantB, Map.of(), s -> List.of(), platform);

        assertThat(a).as("appended once").hasSize(1);
        assertThat(b).hasSize(1);
        assertThat(a.get(0).identity())
                .as("one counter for the whole gateway: identical identity from either tenant")
                .isEqualTo(b.get(0).identity());
        assertThat(a.get(0).identity().countByResolved())
                .as("counts by the FIXED platform identity, not any tenant's scope")
                .containsEntry(LimitAttribute.SCOPE, PlatformCeiling.PLATFORM_SCOPE.toString());

        // and without platform rules the resolver is exactly what it was
        assertThat(LimitResolver.resolve(tenantA, Map.of(), s -> List.of())).isEmpty();
    }

    private static LimitRule ruleOf(List<LimitRule> rules, LimitAmount amount) {
        return rules.stream().filter(r -> r.amount() == amount).findFirst().orElseThrow();
    }
}
