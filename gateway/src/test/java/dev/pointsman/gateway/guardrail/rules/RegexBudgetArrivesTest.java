package dev.pointsman.gateway.guardrail.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.guardrail.detect.RegexScan;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The ReDoS budget was a compiled-in five million char accesses; both regex rules now read
 * {@code pointsman.guardrails.regex-budget-chars}. The shipped value is pinned, and the budget is
 * shown to be what decides between a match and a skip: the same pattern on the same text blocks
 * under a budget that covers it and is skipped (fail-open) under one that does not.
 */
class RegexBudgetArrivesTest {

    private static GuardrailContext input(String content) {
        return new GuardrailContext(Stage.INPUT,
                new ChatCompletionRequest("gpt-4o-mini", List.of(new ChatMessage("user", content)), 256, 0.5, false),
                null, "_anon");
    }

    @Test
    @DisplayName("the shipped budget is five million char accesses, on both rules")
    void shippedDefault() {
        assertThat(RegexScan.DEFAULT_BUDGET).isEqualTo(5_000_000L);
        assertThat(new BlockedPatternRule(new BlockedPatternProperties(true, "enforce", List.of("x"))).regexBudgetChars())
                .isEqualTo(5_000_000L);
        assertThat(new ResponseBlockedPatternRule(new ResponseBlockedPatternProperties(true, "enforce", List.of("x"))).regexBudgetChars())
                .isEqualTo(5_000_000L);
    }

    @Test
    @DisplayName("the configured budget decides: a match under a covering budget, a silent skip under a starved one")
    void theBudgetDecidesMatchOrSkip() {
        // A benign pattern that needs a few hundred accesses to find its match at the end of the text.
        String text = "a".repeat(300) + " forbidden";
        BlockedPatternProperties props = new BlockedPatternProperties(true, "enforce", List.of("forbidden"));
        assertThat(new BlockedPatternRule(props, 100_000L).inspect(input(text)))
                .isInstanceOf(GuardrailDecision.Block.class);
        // Starved to ten accesses, the same pattern on the same text is skipped and the prompt passes.
        assertThat(new BlockedPatternRule(props, 10L).inspect(input(text)))
                .isEqualTo(GuardrailDecision.ALLOW);
    }

    @Test
    @DisplayName("a budget under one is refused, never applied as skip-everything")
    void nonsenseIsRefused() {
        assertThatThrownBy(() -> new BlockedPatternRule(new BlockedPatternProperties(true, "enforce", List.of("x")), 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
