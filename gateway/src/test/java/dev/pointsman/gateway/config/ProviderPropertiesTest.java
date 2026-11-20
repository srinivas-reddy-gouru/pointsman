package dev.pointsman.gateway.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ProviderProperties} compact constructor —
 * verifies that explicit values are preserved and that null values
 * receive the documented defaults.
 */
class ProviderPropertiesTest {

    @Test
    void constructorPreservesAllNonNullValues() {
        var props = new ProviderProperties("gpt-4o", "claude-opus-4-5", "llama3.1");

        assertThat(props.openaiFallbackModel()).isEqualTo("gpt-4o");
        assertThat(props.anthropicFallbackModel()).isEqualTo("claude-opus-4-5");
        assertThat(props.ollamaFallbackModel()).isEqualTo("llama3.1");
    }

    @Test
    void nullOpenAiFallbackDefaultsToGpt4oMini() {
        var props = new ProviderProperties(null, "claude-haiku-4-5", "llama3.2");

        assertThat(props.openaiFallbackModel()).isEqualTo("gpt-4o-mini");
    }

    @Test
    void nullAnthropicFallbackDefaultsToClaudeHaiku() {
        var props = new ProviderProperties("gpt-4o-mini", null, "llama3.2");

        assertThat(props.anthropicFallbackModel()).isEqualTo("claude-haiku-4-5");
    }

    @Test
    void nullOllamaFallbackDefaultsToLlama32() {
        var props = new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", null);

        assertThat(props.ollamaFallbackModel()).isEqualTo("llama3.2");
    }

    @Test
    void allNullsApplyAllDefaults() {
        var props = new ProviderProperties(null, null, null);

        assertThat(props.openaiFallbackModel()).isEqualTo("gpt-4o-mini");
        assertThat(props.anthropicFallbackModel()).isEqualTo("claude-haiku-4-5");
        assertThat(props.ollamaFallbackModel()).isEqualTo("llama3.2");
    }
}
