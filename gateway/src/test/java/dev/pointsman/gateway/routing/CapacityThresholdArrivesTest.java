package dev.pointsman.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.redis.RedisBreaker;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code CAPACITY_THRESHOLD = 0.90} was a private constant the control surface could only
 * describe, never report, until 2026-09-02. It now arrives through the wired constructor as
 * {@code pointsman.routing.capacity-threshold}; the shipped value is pinned.
 */
class CapacityThresholdArrivesTest {

    private static RoutingProperties limits(long tpm) {
        return new RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false,
                Map.of("p", new RoutingProperties.ProviderRateLimit(tpm, 0)));
    }

    @Test
    @DisplayName("the shipped threshold is 0.90: a 1000 tpm provider has 900 of headroom idle")
    void shippedDefault() {
        ProviderHealthRegistry r = new ProviderHealthRegistry(limits(1_000), Optional.empty(), new RedisBreaker());
        assertThat(r.capacityThreshold()).isEqualTo(0.90);
        assertThat(r.tpmHeadroom("p")).isEqualTo(900.0);
    }

    @Test
    @DisplayName("the configured threshold is what headroom is computed against")
    void configuredThresholdMovesHeadroom() {
        ProviderHealthRegistry r = new ProviderHealthRegistry(limits(1_000), Optional.empty(), new RedisBreaker(), 0.5);
        assertThat(r.tpmHeadroom("p")).isEqualTo(500.0);
        assertThat(r.memberTpmHeadroom("p:member", 1_000L)).isEqualTo(500.0);
    }

    @Test
    @DisplayName("a threshold outside (0, 1] is refused")
    void nonsenseIsRefused() {
        assertThatThrownBy(() -> new ProviderHealthRegistry(limits(1_000), Optional.empty(), new RedisBreaker(), 0.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProviderHealthRegistry(limits(1_000), Optional.empty(), new RedisBreaker(), 1.5))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
