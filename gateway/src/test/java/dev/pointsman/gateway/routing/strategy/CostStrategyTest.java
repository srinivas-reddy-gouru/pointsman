package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.registry.TestRegistries;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link CostStrategy} — cheapest configured price wins. */
class CostStrategyTest {

    private final PricingProperties pricing = new PricingProperties(Map.of(
            "gpt-4o-mini", new PricingProperties.ModelRate(           // blended $/1k = 0.00075
                    new BigDecimal("0.00015"), new BigDecimal("0.0006")),
            "claude-haiku-4-5", new PricingProperties.ModelRate(      // blended $/1k = 0.0048
                    new BigDecimal("0.0008"), new BigDecimal("0.004"))));
    private final CostStrategy strategy = TestRegistries.costStrategy(pricing);

    private static final RouteCandidate GPT = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate CLAUDE = RouteCandidate.of("anthropic", "claude-haiku-4-5");
    private static final RouteCandidate LLAMA = RouteCandidate.of("ollama", "llama3.3");  // unpriced

    private static final RoutingContext CTX = RoutingContext.of("chat-smart", "_anon");

    @Test
    void cheapestPricedCandidateWins() {
        RoutingDecision d = strategy.select(CTX, List.of(CLAUDE, GPT));
        assertThat(d.candidate()).isEqualTo(GPT);
        assertThat(d.strategy()).isEqualTo("cost-based");
        assertThat(d.decisionId()).isNotBlank();
    }

    @Test
    void anUnpricedModelReadsAsFreeSoItWins() {
        // ollama has no configured rate → cost 0 → cheapest (correct for a local deployment).
        assertThat(strategy.select(CTX, List.of(GPT, CLAUDE, LLAMA)).candidate()).isEqualTo(LLAMA);
    }

    @Test
    void tiesKeepTheEarlierCandidate() {
        RouteCandidate gptA = RouteCandidate.of("openai", "gpt-4o-mini");
        RouteCandidate gptB = RouteCandidate.of("azure", "gpt-4o-mini");   // same model → same price
        assertThat(strategy.select(CTX, List.of(gptA, gptB)).candidate()).isEqualTo(gptA);
    }
}
