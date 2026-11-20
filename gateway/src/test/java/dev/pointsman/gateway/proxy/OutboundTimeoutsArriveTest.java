package dev.pointsman.gateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The two outbound timeouts were literals inside {@code build()} until 2026-09-02: a 60s read
 * fallback for a provider row without {@code timeout_ms}, and a 10s TCP connect. Both now arrive
 * through the wired constructor; the shipped values are pinned so the lift changed nothing.
 */
class OutboundTimeoutsArriveTest {

    private static RegistrySnapshot.ProviderEntry row(Integer timeoutMs) {
        return new RegistrySnapshot.ProviderEntry("vendor", "openai_compatible", "http://localhost:9/v1",
                Map.of(), Map.of(), timeoutMs, true, "env:HOME", true);
    }

    private static DynamicChatModelCache cache(long readMs, long connectMs) {
        return new DynamicChatModelCache(new SimpleMeterRegistry(), ObservationRegistry.NOOP,
                Optional.empty(), 256, readMs, connectMs);
    }

    @Test
    @DisplayName("the shipped defaults are the literals they replaced")
    void shippedDefaults() {
        DynamicChatModelCache c = new DynamicChatModelCache(new SimpleMeterRegistry());
        assertThat(c.defaultTimeoutMs()).isEqualTo(60_000L);
        assertThat(c.connectTimeoutMs()).isEqualTo(10_000L);
        assertThat(c.readTimeoutFor(row(null))).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    @DisplayName("a row without timeout_ms gets the configured default; a row with one keeps its own")
    void theDefaultReadTimeoutIsConfigured() {
        DynamicChatModelCache c = cache(1_234L, 567L);
        assertThat(c.readTimeoutFor(row(null))).isEqualTo(Duration.ofMillis(1_234));
        assertThat(c.readTimeoutFor(row(99))).isEqualTo(Duration.ofMillis(99));
        assertThat(c.connectTimeoutMs()).isEqualTo(567L);
    }

    @Test
    @DisplayName("a non-positive timeout is refused at boot, not applied as zero")
    void nonsenseIsRefused() {
        assertThatThrownBy(() -> cache(0, 10_000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cache(60_000, -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
