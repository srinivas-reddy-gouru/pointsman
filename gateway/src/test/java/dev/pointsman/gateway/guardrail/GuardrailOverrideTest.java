package dev.pointsman.gateway.guardrail;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Parsing of the {@code X-Guardrails} header into a skip list. */
class GuardrailOverrideTest {

    @Test
    void blankOrAbsentSkipsNothing() {
        assertThat(GuardrailOverride.parse(null).isNone()).isTrue();
        assertThat(GuardrailOverride.parse("").isNone()).isTrue();
        assertThat(GuardrailOverride.parse("   ").isNone()).isTrue();
    }

    @Test
    void noneOrOffSkipsEverything() {
        assertThat(GuardrailOverride.parse("none").skipAll()).isTrue();
        assertThat(GuardrailOverride.parse("OFF").skipAll()).isTrue();
        assertThat(GuardrailOverride.parse("none").shouldSkip("anything")).isTrue();
    }

    @Test
    void aCommaListSkipsThoseNamesCaseInsensitively() {
        GuardrailOverride ov = GuardrailOverride.parse("Secrets, PII ,blocked-pattern");
        assertThat(ov.skipAll()).isFalse();
        assertThat(ov.shouldSkip("secrets")).isTrue();
        assertThat(ov.shouldSkip("pii")).isTrue();
        assertThat(ov.shouldSkip("blocked-pattern")).isTrue();
        assertThat(ov.shouldSkip("max-messages")).isFalse(); // not listed → still runs
    }
}
