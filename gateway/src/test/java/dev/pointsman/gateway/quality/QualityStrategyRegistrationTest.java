package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategies;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR decision 1 (AQ26, AQ32, AQ43): a group that names quality-guarded while the feature is off REFUSES startup;
 * the flag-gated legacy names keep degrading exactly as before.
 */
class QualityStrategyRegistrationTest {

    static RoutingProperties groups(String strategy) {
        return new RoutingProperties(List.of(), "openai", Map.of("g", new RoutingProperties.ModelGroup(strategy,
                List.of(new RoutingProperties.Candidate("openai", "m", 1)))));
    }

    @Test
    void aGroupNamingQualityGuardedWithTheFeatureOffRefusesStartup() {
        assertThatThrownBy(() -> new RoutingStrategyRegistry(List.of(new WeightedRandomStrategy(), new PriorityStrategy()),
                "weighted-random", groups("quality-guarded")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("never replaced by the default strategy");
    }

    @Test
    void aDefaultStrategyOfQualityGuardedWithTheFeatureOffRefusesStartup() {
        assertThatThrownBy(() -> new RoutingStrategyRegistry(List.of(new WeightedRandomStrategy()),
                "quality-guarded", groups("weighted-random")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theLegacyFlagGatedNamesStillDegradeUnchanged() {
        RoutingStrategyRegistry r = new RoutingStrategyRegistry(List.of(new WeightedRandomStrategy()),
                "weighted-random", groups("bandit"));
        assertThat(r.get("bandit").name()).isEqualTo(WeightedRandomStrategy.NAME);
        assertThat(r.degradedGroups()).containsEntry("g", "bandit");
    }

    @Test
    void theNameIsInTheClosedVocabularyAndMarkedNonDegradable() {
        assertThat(RoutingStrategies.canonicalNames()).contains("quality-guarded");
        assertThat(RoutingStrategies.mustNotDegrade("quality-guarded")).isTrue();
        assertThat(RoutingStrategies.mustNotDegrade("bandit")).isFalse();
        assertThat(RoutingStrategies.mustNotDegrade("lints")).isFalse();
        assertThat(RoutingStrategies.mustNotDegrade("jev")).isFalse();
    }
}
