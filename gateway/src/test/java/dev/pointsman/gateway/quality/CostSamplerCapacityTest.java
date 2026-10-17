package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * R2 (review 17 Oct 2026): the cost sampler's in-memory state is bounded, and what each bound does when it is reached is
 * the safe thing - a dropped scope returns to declared prices, an arm beyond its scope's cap is ranked from the prior, and
 * a feedback label is never forgotten to make room (forgetting could re-admit an excluded model). The measured
 * population and churn are in the campaign's R2 record; this pins the mechanism.
 */
class CostSamplerCapacityTest {

    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "cheap", new PricingProperties.ModelRate(new BigDecimal("0.0001"), new BigDecimal("0.0002")),
            "dear", new PricingProperties.ModelRate(new BigDecimal("0.01"), new BigDecimal("0.02")))));
    final RandomGenerator rng = RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(17L);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    static RouteCandidate arm(String provider, String model) {
        return RouteCandidate.of(provider, model);
    }

    double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    double observations(String kind) {
        var c = meters.find("pointsman.quality.cost_selector.observations").tag("kind", kind).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void r2_scopesBeyondTheCapEvictTheLeastRecentlyUsedWhichReturnsItToDeclaredPrices() {
        QualityCostSelector s = new QualityCostSelector(meters, () -> rng, 3, 8, 10);
        List<RouteCandidate> group = List.of(arm("v", "cheap"), arm("v", "dear"));
        for (String t : List.of("t1", "t2", "t3")) {
            s.servedIn("group|" + t + "|g", group, arm("v", "cheap"), new Usage(100, 4000, 4100), registry.snapshot(), 100);
        }
        s.chooseIn("group|t1|g", group, registry.snapshot(), 100);   // t1 is used again: t2 is now the oldest
        s.servedIn("group|t4|g", group, arm("v", "cheap"), new Usage(100, 4000, 4100), registry.snapshot(), 100);
        assertThat(s.scopes()).as("never more than the cap").hasSize(3)
                .contains("group|t1|g", "group|t4|g").doesNotContain("group|t2|g");
        assertThat(meters.counter("pointsman.cost_sampler.evictions", "what", "scope").count()).isEqualTo(1.0);
        assertThat(s.snapshotOf("group|t2|g")).as("evicted = back to declared prices, the static rule").isEmpty();
        assertThat(gauge("pointsman.cost_sampler.scopes")).isEqualTo(3.0);
    }

    @Test
    void r2_anArmBeyondTheScopeCapIsRankedFromThePriorAndItsObservationsAreDroppedAndCounted() {
        QualityCostSelector s = new QualityCostSelector(meters, () -> rng, 10, 2, 10);
        List<RouteCandidate> group = List.of(arm("a", "dear"), arm("b", "dear"), arm("c", "cheap"));
        s.servedIn("group|t|g", group, arm("a", "dear"), new Usage(100, 50, 150), registry.snapshot(), 100);
        assertThat(s.snapshotOf("group|t|g")).as("two arms stored, the cap").hasSize(2);
        // the third arm is still offered and ranked - from its declared price - so a capped scope is never a refusal
        int cheap = 0;
        for (int i = 0; i < 100; i++) {
            if (s.chooseIn("group|t|g", group, registry.snapshot(), 100).model().equals("cheap")) cheap++;
        }
        assertThat(cheap).as("100x cheaper on declared price").isGreaterThanOrEqualTo(95);
        s.servedIn("group|t|g", group, arm("c", "cheap"), new Usage(100, 50, 150), registry.snapshot(), 100);
        assertThat(s.snapshotOf("group|t|g")).hasSize(2).doesNotContainKey("c:cheap");
        assertThat(observations("arm_cap")).isPositive();
        assertThat(gauge("pointsman.cost_sampler.arms")).isEqualTo(2.0);
    }

    @Test
    void r2_labelsAreNeverEvictedAndANewLabelScopeBeyondTheCapIsRefusedAndCounted() {
        QualityCostSelector s = new QualityCostSelector(meters, () -> rng, 10, 8, 2);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        for (int i = 0; i < 12; i++) {
            s.labelled(a, "p", "cheap", false);
            s.labelled(b, "p", "cheap", false);
        }
        for (int i = 0; i < 12; i++) {
            s.labelled(c, "p", "cheap", false);   // a third label scope: refused
        }
        assertThat(s.belowFloor(a, "p", "cheap", 0.8)).as("existing exclusions survive").isTrue();
        assertThat(s.belowFloor(b, "p", "cheap", 0.8)).isTrue();
        assertThat(s.belowFloor(c, "p", "cheap", 0.8)).as("the refused scope has no labels").isFalse();
        assertThat(observations("label_scope_refused")).isEqualTo(12.0);
        assertThat(gauge("pointsman.cost_sampler.label_scopes")).isEqualTo(2.0);
        // and cost-state churn never touches labels: the label scopes are a separate map
        QualityCostSelector churn = new QualityCostSelector(new SimpleMeterRegistry(), () -> rng, 1, 8, 10);
        for (int i = 0; i < 12; i++) churn.labelled(a, "p", "cheap", false);
        for (int t = 0; t < 50; t++) {
            churn.chooseIn("group|t" + t + "|g", List.of(arm("v", "cheap")), registry.snapshot(), 100);
        }
        assertThat(churn.belowFloor(a, "p", "cheap", 0.8)).isTrue();
    }

    @Test
    void r2_capacitiesBelowOneAreRefused() {
        assertThatThrownBy(() -> new QualityCostSelector(meters, () -> rng, 0, 8, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least 1");
    }
}
