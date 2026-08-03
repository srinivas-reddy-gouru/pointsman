package io.illg.gateway.core.store;

import io.illg.gateway.core.limit.CalendarAnchor;
import io.illg.gateway.core.limit.LimitAction;
import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitRule;
import io.illg.gateway.core.limit.LimitWindow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The entity maps to the domain record and back WITH NOTHING LOST - the reflective preservation
 * discipline ({@code MutatorFieldPreservationTest}'s shape): the fixture is proven fully
 * populated BY REFLECTION over the record's components, so a component added to {@code LimitRule}
 * later cannot be silently skipped by this pin - an under-populated fixture fails before the
 * round-trip runs, and a mapping that drops any field fails the equality after it.
 */
class LimitRuleMappingTest {

    /** Every component non-null, every collection non-empty, every optional present. DEGRADE
     *  since the target column landed: it is the one action every component is legal on. */
    private static LimitRule fullyPopulated() {
        return new LimitRule(
                UUID.fromString("11111111-2222-3333-4444-555555555555"),
                UUID.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa"),
                Map.of(LimitAttribute.MODEL, "gpt-4o",
                        LimitAttribute.ENVIRONMENT, "prod"),
                List.of(LimitAttribute.PRINCIPAL, LimitAttribute.MODEL),
                LimitAmount.COST,
                new BigDecimal("300.5"),
                new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
                        new CalendarAnchor(ZoneId.of("Asia/Kolkata"), LocalTime.of(9, 0), 1)),
                LimitAction.DEGRADE,
                LimitAttribute.SCOPE,
                Duration.ofHours(6),
                "gpt-4o-mini");
    }

    @Test
    @DisplayName("the fixture is FULLY populated - proven reflectively, so a new component cannot dodge this pin")
    void fixtureIsFullyPopulated() throws Exception {
        LimitRule fixture = fullyPopulated();
        for (RecordComponent component : LimitRule.class.getRecordComponents()) {
            Object value = component.getAccessor().invoke(fixture);
            assertThat(value).as("component '%s' must be populated in the round-trip fixture - "
                    + "an absent component is a mapping hole this suite would never see",
                    component.getName()).isNotNull();
            if (value instanceof Collection<?> c) {
                assertThat(c).as("collection component '%s'", component.getName()).isNotEmpty();
            }
            if (value instanceof Map<?, ?> m) {
                assertThat(m).as("map component '%s'", component.getName()).isNotEmpty();
            }
        }
    }

    @Test
    @DisplayName("domain -> entity -> domain loses nothing, down to budget scale and structure order")
    void fullyPopulatedRuleRoundTrips() {
        LimitRule original = fullyPopulated();
        LimitRule reloaded = LimitRuleEntity.fromDomain(original).toDomain();
        assertThat(reloaded).isEqualTo(original);
    }

    @Test
    @DisplayName("the minimal rule round-trips too: empty structures, rolling window, no duration")
    void minimalRuleRoundTrips() {
        LimitRule minimal = new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("100"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 5, LimitWindow.Unit.MINUTE, null),
                LimitAction.WARN, LimitAttribute.SCOPE, null);
        assertThat(LimitRuleEntity.fromDomain(minimal).toDomain()).isEqualTo(minimal);
    }

    @Test
    @DisplayName("a THROTTLE rule round-trips - the write path accepts the third rung now that the engine honours it")
    void throttleRuleRoundTrips() {
        LimitRule throttle = new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("100"),
                new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                LimitAction.THROTTLE, LimitAttribute.SCOPE, null);
        assertThat(LimitRuleEntity.fromDomain(throttle).toDomain()).isEqualTo(throttle);
    }

    @Test
    @DisplayName("an unimplemented action REFUSES AT THE WRITE PATH, naming itself - it is never silently stored as a value nothing honours")
    void unimplementedActionRefusesAtTheWritePath() {
        // THROTTLE and DEGRADE left this list when their rungs shipped; HALT_SESSION remains
        // behind its ruling (sessions do not exist yet)
        for (LimitAction pending : List.of(LimitAction.HALT_SESSION)) {
            LimitRule rule = new LimitRule(UUID.randomUUID(), UUID.randomUUID(),
                    Map.of(), List.of(), LimitAmount.REQUESTS, new BigDecimal("100"),
                    new LimitWindow(LimitWindow.Kind.ROLLING, 1, LimitWindow.Unit.MINUTE, null),
                    pending, LimitAttribute.SCOPE, null);
            assertThatThrownBy(() -> LimitRuleEntity.fromDomain(rule))
                    .as("%s must refuse, not become BLOCK - stricter-than-asked is still a "
                            + "control that accepts a value and does not honour it", pending)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(pending.name())
                    .hasMessageContaining("not yet implemented");
        }
    }
}
