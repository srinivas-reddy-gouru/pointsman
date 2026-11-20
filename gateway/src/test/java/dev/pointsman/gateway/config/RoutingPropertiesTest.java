package dev.pointsman.gateway.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link RoutingProperties} compact constructor —
 * verifies defaults are applied when values are absent.
 */
class RoutingPropertiesTest {

    @Test
    void constructorPreservesNonNullValues() {
        var rule  = new RoutingProperties.RoutingRule("openai", List.of("^gpt-", "^o[13]-"));
        var props = new RoutingProperties(List.of(rule), "anthropic");

        assertThat(props.defaultProvider()).isEqualTo("anthropic");
        assertThat(props.rules()).hasSize(1);
        assertThat(props.rules().get(0).provider()).isEqualTo("openai");
        assertThat(props.rules().get(0).patterns()).containsExactly("^gpt-", "^o[13]-");
    }

    @Test
    void nullDefaultProviderFallsBackToOpenAi() {
        var props = new RoutingProperties(List.of(), null);

        assertThat(props.defaultProvider()).isEqualTo("openai");
    }

    @Test
    void blankDefaultProviderFallsBackToOpenAi() {
        var props = new RoutingProperties(List.of(), "   ");

        assertThat(props.defaultProvider()).isEqualTo("openai");
    }

    @Test
    void nullRulesDefaultToEmptyList() {
        var props = new RoutingProperties(null, "openai");

        assertThat(props.rules()).isNotNull().isEmpty();
    }

    @Test
    void routingRuleRecordExposesProviderAndPatterns() {
        var rule = new RoutingProperties.RoutingRule("ollama", List.of("^llama", "^mistral", "^phi"));

        assertThat(rule.provider()).isEqualTo("ollama");
        assertThat(rule.patterns()).containsExactly("^llama", "^mistral", "^phi");
    }

    @Test
    void multipleRulesPreservedInOrder() {
        var r1 = new RoutingProperties.RoutingRule("openai",    List.of("^gpt-"));
        var r2 = new RoutingProperties.RoutingRule("anthropic", List.of("^claude-"));
        var r3 = new RoutingProperties.RoutingRule("ollama",    List.of("^llama"));
        var props = new RoutingProperties(List.of(r1, r2, r3), "openai");

        assertThat(props.rules()).extracting(RoutingProperties.RoutingRule::provider)
                .containsExactly("openai", "anthropic", "ollama");
    }
}
