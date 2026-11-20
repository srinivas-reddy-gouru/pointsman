package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The cost-state read (review of the repair campaign, 17 October 2026): what the API and the Belief page show for a
 * member must be the quantity selection actually uses. After N1 an arm with no evidence of its own is centred on the
 * group's pooled multiplier; the read still reported 1.00x for it.
 */
class CostStateReadTest {

    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "a", new PricingProperties.ModelRate(new BigDecimal("0.001"), new BigDecimal("0.002")),
            "b", new PricingProperties.ModelRate(new BigDecimal("0.001"), new BigDecimal("0.002")))));
    final RandomGenerator rng = RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(3L);
    final QualityCostSelector s = new QualityCostSelector(new SimpleMeterRegistry(), () -> rng);
    final List<RouteCandidate> group = List.of(RouteCandidate.of("v", "a"), RouteCandidate.of("v", "b"));

    QualityCostSelector.ArmView view(String model) {
        return s.arms("g|t|cs").stream().filter(v -> v.model().equals(model)).findFirst().orElseThrow();
    }

    @Test
    void anUnobservedMemberIsReadAtTheCentreSelectionUses() {
        // 'a' costs about a sixth of its estimate: (10 x 0.001 + 20 x 0.002) / (100 x 0.001 + 256 x 0.002)
        for (int i = 0; i < 40; i++) {
            s.servedIn("g|t|cs", group, group.get(0), new Usage(10, 20, 30), registry.snapshot(), 100);
        }
        double pooled = Math.exp(Math.log((10 * 0.001 + 20 * 0.002) / (100 * 0.001 + 256 * 0.002)));
        assertThat(view("b").costVsDeclared()).as("b has no evidence of its own; selection centres it on the group")
                .isCloseTo(pooled, within(0.02));
    }

    @Test
    @DisplayName("F3: applied updates are counted per member, cumulatively, apart from the discounted observations")
    void appliedUpdatesAreCountedApartFromTheDiscountedObservations() {
        for (int i = 0; i < 400; i++) {
            s.servedIn("g|t|cs", group, group.get(i % 2), new Usage(10, 20, 30), registry.snapshot(), 100);
        }
        s.servedIn("g|t|cs", group, group.get(1), null, registry.snapshot(), 100);   // no usage: reliability only
        s.failedIn("g|t|cs", group, group.get(0));
        assertThat(view("a").observations()).as("observations is discounted: it is not the number of updates applied")
                .isLessThan(view("a").pricedUpdates());
        assertThat(view("a").pricedUpdates()).isEqualTo(200L);
        assertThat(view("b").pricedUpdates()).isEqualTo(200L);
        assertThat(view("b").reliabilityUpdates()).isEqualTo(1L);
        assertThat(view("a").failureUpdates()).isEqualTo(1L);
        assertThat(s.instance()).as("the counts are bound to this sampler").hasSize(36)
                .isNotEqualTo(new QualityCostSelector(null, () -> rng).instance());
    }

    @Test
    void onDayOneTheReadSaysAsDeclared() {
        s.chooseIn("g|t|cs", group, registry.snapshot(), 100);
        assertThat(view("a").costVsDeclared()).isEqualTo(1.0);
        assertThat(view("b").costVsDeclared()).isEqualTo(1.0);
    }
}
