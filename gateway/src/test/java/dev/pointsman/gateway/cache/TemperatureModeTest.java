package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Lenient parsing of the {@code temperature-mode} config value / {@code X-Cache-Temperature-Mode} header. */
class TemperatureModeTest {

    @Test
    void parsesCanonicalTokens() {
        assertThat(TemperatureMode.parse("exact-only")).isEqualTo(TemperatureMode.EXACT_ONLY);
        assertThat(TemperatureMode.parse("full")).isEqualTo(TemperatureMode.FULL);
        assertThat(TemperatureMode.parse("probabilistic")).isEqualTo(TemperatureMode.PROBABILISTIC);
    }

    @Test
    void parsesIsCaseAndSeparatorInsensitive() {
        assertThat(TemperatureMode.parse("EXACT_ONLY")).isEqualTo(TemperatureMode.EXACT_ONLY);
        assertThat(TemperatureMode.parse(" Exact ")).isEqualTo(TemperatureMode.EXACT_ONLY);
        assertThat(TemperatureMode.parse("Cache-All")).isEqualTo(TemperatureMode.FULL);
        assertThat(TemperatureMode.parse("GPTCache")).isEqualTo(TemperatureMode.PROBABILISTIC);
    }

    @Test
    void blankOrUnknownReturnsNullSoCallerFallsBackToDefault() {
        assertThat(TemperatureMode.parse(null)).isNull();
        assertThat(TemperatureMode.parse("")).isNull();
        assertThat(TemperatureMode.parse("  ")).isNull();
        assertThat(TemperatureMode.parse("nonsense")).isNull();
    }
}
