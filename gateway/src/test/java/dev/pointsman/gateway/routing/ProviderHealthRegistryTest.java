package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ProviderHealthRegistry} — outbound TPM/RPM sliding window and availability check.
 */
class ProviderHealthRegistryTest {

    private static RoutingProperties propsWithLimits(long tpm, long rpm) {
        return new RoutingProperties(
                List.of(), "openai", Map.of(), null, null, null, false,
                Map.of("openai", new RoutingProperties.ProviderRateLimit(tpm, rpm)));
    }

    @Test
    void freshRegistryReturnsZeroCounters() {
        ProviderHealthRegistry registry = new ProviderHealthRegistry(
                new RoutingProperties(List.of(), "openai"));

        assertThat(registry.getCurrentTpm("openai")).isZero();
        assertThat(registry.getCurrentRpm("openai")).isZero();
    }

    @Test
    void recordsOutboundAccumulatesTokensAndRequests() {
        ProviderHealthRegistry registry = new ProviderHealthRegistry(
                new RoutingProperties(List.of(), "openai"));

        registry.recordOutbound("openai", 100, 50);
        registry.recordOutbound("openai", 200, 100);

        assertThat(registry.getCurrentTpm("openai")).isEqualTo(450);   // 100+50 + 200+100
        assertThat(registry.getCurrentRpm("openai")).isEqualTo(2);
    }

    @Test
    void isAvailableTrueWhenNoLimitConfigured() {
        ProviderHealthRegistry registry = new ProviderHealthRegistry(
                new RoutingProperties(List.of(), "openai"));

        // Even after many tokens, providers without configured limits are always available.
        registry.recordOutbound("openai", 999_999, 0);
        assertThat(registry.isAvailable("openai", 1)).isTrue();
    }

    @Test
    void isAvailableTrueWhenBelowNinetyPercentThreshold() {
        ProviderHealthRegistry registry = new ProviderHealthRegistry(propsWithLimits(10_000, 100));

        registry.recordOutbound("openai", 5_000, 0);   // 5000 TPM out of 10 000 — 50%

        assertThat(registry.isAvailable("openai", 100)).isTrue();
    }

    @Test
    void isAvailableFalseWhenTpmHeadroomExhausted() {
        ProviderHealthRegistry registry = new ProviderHealthRegistry(propsWithLimits(10_000, 100));

        registry.recordOutbound("openai", 9_500, 0);   // 95% of 10 000 limit

        // 90% threshold = 9 000. Current = 9 500. No headroom for even 1 token.
        assertThat(registry.isAvailable("openai", 1)).isFalse();
    }

    @Test
    void isAvailableFalseWhenRpmHeadroomExhausted() {
        ProviderHealthRegistry registry = new ProviderHealthRegistry(propsWithLimits(1_000_000, 10));

        for (int i = 0; i < 10; i++) {
            registry.recordOutbound("openai", 1, 1);   // 10 requests — 100% RPM
        }

        // 90% threshold = 9 requests. Current = 10 > 9.
        assertThat(registry.isAvailable("openai", 1)).isFalse();
    }

    @Test
    void countersAreIsolatedByProvider() {
        ProviderHealthRegistry registry = new ProviderHealthRegistry(propsWithLimits(10_000, 100));

        registry.recordOutbound("openai",    5_000, 0);
        registry.recordOutbound("anthropic", 500,   0);

        assertThat(registry.getCurrentTpm("openai")).isEqualTo(5_000);
        assertThat(registry.getCurrentTpm("anthropic")).isEqualTo(500);
    }
}
