package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CachePropertiesTest {

    private static CacheProperties props(Map<String, Integer> modelTtlHours) {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "e", false)),
                modelTtlHours);
    }

    @Test
    void perModelTtlOverridesBase() {
        var props = props(Map.of("gpt-4o", 1, "claude-haiku-4-5", 48));
        assertThat(props.l2TtlFor("gpt-4o")).isEqualTo(Duration.ofHours(1));
        assertThat(props.l2TtlFor("claude-haiku-4-5")).isEqualTo(Duration.ofHours(48));
    }

    @Test
    void unlistedOrNullModelFallsBackToBaseTtl() {
        var props = props(Map.of("gpt-4o", 1));
        assertThat(props.l2TtlFor("some-other-model")).isEqualTo(Duration.ofHours(24));
        assertThat(props.l2TtlFor(null)).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void nonPositiveOverrideIsIgnored() {
        var props = props(Map.of("gpt-4o", 0));
        assertThat(props.l2TtlFor("gpt-4o")).isEqualTo(Duration.ofHours(24)); // 0 → base
    }

    @Test
    void absentMapDefaultsToEmptyAndBaseTtl() {
        var props = props(null); // compact constructor defaults to Map.of()
        assertThat(props.l2TtlFor("gpt-4o")).isEqualTo(Duration.ofHours(24));
    }
}
