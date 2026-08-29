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

    /**
     * MOVER, and the name it used to carry was the defect stated as intent: an unpriced model read
     * as free and therefore won. Because this strategy is deterministic that was total capture -
     * one unpriced row took 100 percent of a group's traffic - so it is now DROPPED from selection.
     * A deliberately free local deployment declares 0 and still wins; the admin door already draws
     * that line ("set explicit rates (0 for a deliberately free model)"). See
     * CostStrategyUnpricedTest.
     */
    @Test
    void anUnpricedModelIsDroppedRatherThanTreatedAsFree() {
        // ollama has no configured rate → undeclared, not free → excluded, and the cheapest
        // PRICED candidate wins instead.
        assertThat(strategy.select(CTX, List.of(GPT, CLAUDE, LLAMA)).candidate()).isEqualTo(GPT);
    }

    @Test
    void tiesKeepTheEarlierCandidate() {
        RouteCandidate gptA = RouteCandidate.of("openai", "gpt-4o-mini");
        RouteCandidate gptB = RouteCandidate.of("azure", "gpt-4o-mini");   // same model → same price
        assertThat(strategy.select(CTX, List.of(gptA, gptB)).candidate()).isEqualTo(gptA);
    }
}
