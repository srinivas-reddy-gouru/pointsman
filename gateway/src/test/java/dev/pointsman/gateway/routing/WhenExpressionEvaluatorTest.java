package dev.pointsman.gateway.routing;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link WhenExpressionEvaluator} — SpEL conditional routing.
 */
class WhenExpressionEvaluatorTest {

    private final WhenExpressionEvaluator evaluator = new WhenExpressionEvaluator();

    @Test
    void nullExpressionAlwaysMatches() {
        assertThat(evaluator.matches(null, Map.of(), "_anon", "chat")).isTrue();
    }

    @Test
    void blankExpressionAlwaysMatches() {
        assertThat(evaluator.matches("  ", Map.of(), "_anon", "chat")).isTrue();
    }

    @Test
    void trueExpressionMatches() {
        assertThat(evaluator.matches("true", Map.of(), "_anon", "chat")).isTrue();
    }

    @Test
    void falseExpressionDoesNotMatch() {
        assertThat(evaluator.matches("false", Map.of(), "_anon", "chat")).isFalse();
    }

    @Test
    void headerConditionMatchesWhenHeaderPresent() {
        Map<String, String> headers = Map.of("x-priority", "high");
        assertThat(evaluator.matches("#headers['x-priority'] == 'high'", headers, "_anon", "chat")).isTrue();
    }

    @Test
    void headerConditionDoesNotMatchWhenHeaderAbsent() {
        assertThat(evaluator.matches("#headers['x-priority'] == 'high'", Map.of(), "_anon", "chat")).isFalse();
    }

    @Test
    void tenantIdConditionMatches() {
        assertThat(evaluator.matches("#tenantId == 'premium-corp'", Map.of(), "premium-corp", "chat")).isTrue();
        assertThat(evaluator.matches("#tenantId == 'premium-corp'", Map.of(), "other-corp", "chat")).isFalse();
    }

    @Test
    void modelConditionMatches() {
        assertThat(evaluator.matches("#model == 'chat-fast'", Map.of(), "_anon", "chat-fast")).isTrue();
        assertThat(evaluator.matches("#model == 'chat-fast'", Map.of(), "_anon", "chat-smart")).isFalse();
    }

    @Test
    void compoundOrConditionMatches() {
        Map<String, String> headers = Map.of("x-tier", "premium");
        assertThat(evaluator.matches(
                "#headers['x-tier'] == 'premium' or #tenantId == 'special'",
                headers, "regular", "chat")).isTrue();
    }

    @Test
    void invalidExpressionFailsOpenReturnsFalse() {
        // A null-dereference on a missing header should not throw — it fails open (returns false).
        // SpEL's null-safe operator is ?. but without it, accessing a missing key returns null.
        // The evaluator should catch the exception and return false.
        assertThat(evaluator.matches("#headers['missing'].length() > 5", Map.of(), "_anon", "chat")).isFalse();
    }

    @Test
    void compiledExpressionIsCachedAcrossCalls() {
        String expr = "#tenantId == 'same'";
        // Call twice — should reuse the compiled expression without errors.
        assertThat(evaluator.matches(expr, Map.of(), "same", "chat")).isTrue();
        assertThat(evaluator.matches(expr, Map.of(), "different", "chat")).isFalse();
    }
}
