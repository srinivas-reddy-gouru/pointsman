package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.routing.ProviderHealthRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link RateLimitAwareStrategy} — picks the candidate with the lowest current TPM.
 */
class RateLimitAwareStrategyTest {

    private static final RoutingContext CTX = RoutingContext.of("chat", "_anon");

    private static ProviderHealthRegistry registry() {
        return new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai"));
    }

    @Test
    void picksFirstCandidateWhenBothUnused() {
        ProviderHealthRegistry reg = registry();
        RateLimitAwareStrategy strategy = new RateLimitAwareStrategy(reg);
        List<RouteCandidate> candidates = List.of(
                RouteCandidate.of("openai",    "gpt-4o-mini",    1),
                RouteCandidate.of("anthropic", "claude-haiku",   1));

        RoutingDecision decision = strategy.select(CTX, candidates);

        // Both have 0 TPM; the minimum comparator keeps the first (earlier in list).
        assertThat(decision.candidate().providerName()).isEqualTo("openai");
    }

    @Test
    void prefersProviderWithLowerTpm() {
        ProviderHealthRegistry reg = registry();
        reg.recordOutbound("openai", 10_000, 5_000);   // 15 000 tokens

        RateLimitAwareStrategy strategy = new RateLimitAwareStrategy(reg);
        List<RouteCandidate> candidates = List.of(
                RouteCandidate.of("openai",    "gpt-4o-mini",  1),
                RouteCandidate.of("anthropic", "claude-haiku", 1));

        RoutingDecision decision = strategy.select(CTX, candidates);

        assertThat(decision.candidate().providerName()).isEqualTo("anthropic");   // 0 TPM < 15 000 TPM
    }

    @Test
    void strategyNameIsRateLimitAware() {
        RateLimitAwareStrategy strategy = new RateLimitAwareStrategy(registry());
        assertThat(strategy.name()).isEqualTo("rate-limit-aware");
    }

    @Test
    void singleCandidateIsAlwaysChosen() {
        ProviderHealthRegistry reg = registry();
        reg.recordOutbound("openai", 999_999, 0);

        RateLimitAwareStrategy strategy = new RateLimitAwareStrategy(reg);
        List<RouteCandidate> candidates = List.of(RouteCandidate.of("openai", "gpt-4o-mini", 1));

        RoutingDecision decision = strategy.select(CTX, candidates);
        assertThat(decision.candidate().providerName()).isEqualTo("openai");
    }
}
