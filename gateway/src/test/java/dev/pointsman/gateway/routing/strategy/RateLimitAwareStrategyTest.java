package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.routing.ProviderHealthRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link RateLimitAwareStrategy} - the {@code usage} strategy, which picks the
 * candidate with the most remaining HEADROOM against its declared ceiling. It used to pick the
 * lowest raw TPM, which is a different quantity and only agrees when the ceilings match.
 */
class RateLimitAwareStrategyTest {

    private static final RoutingContext CTX = RoutingContext.of("chat", "_anon");

    private static ProviderHealthRegistry registry() {
        return new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai"));
    }

    /** Both providers on the SAME ceiling, so headroom order and raw-TPM order agree and the test
     *  is about the preference rather than about which quantity is being ranked. */
    private static ProviderHealthRegistry registryWithEqualLimits() {
        return new ProviderHealthRegistry(new RoutingProperties(
                List.of(), null, java.util.Map.of(), null, null, null, false,
                java.util.Map.of(
                        "openai",    new RoutingProperties.ProviderRateLimit(1_000_000, 0),
                        "anthropic", new RoutingProperties.ProviderRateLimit(1_000_000, 0))));
    }

    @Test
    void picksFirstCandidateWhenBothUnused() {
        ProviderHealthRegistry reg = registry();
        RateLimitAwareStrategy strategy = new RateLimitAwareStrategy(reg);
        List<RouteCandidate> candidates = List.of(
                RouteCandidate.of("openai",    "gpt-4o-mini",    1),
                RouteCandidate.of("anthropic", "claude-haiku",   1));

        RoutingDecision decision = strategy.select(CTX, candidates);

        // No declared limits at all: both have infinite headroom, so this ties and the documented
        // tie-break keeps the earlier candidate - the strategy behaves like priority, which is the
        // honest answer when the operator has declared no ceiling to rank against.
        assertThat(decision.candidate().providerName()).isEqualTo("openai");
    }

    /** MOVER: this used to pass against a registry with NO declared limits, where raw TPM
     *  separated the providers but headroom does not - which is exactly the defect. It now
     *  declares equal ceilings, so there is real headroom to prefer. */
    @Test
    void prefersProviderWithMoreHeadroom() {
        ProviderHealthRegistry reg = registryWithEqualLimits();
        reg.recordOutbound("openai", 10_000, 5_000);   // 15 000 tokens against a 1M ceiling

        RateLimitAwareStrategy strategy = new RateLimitAwareStrategy(reg);
        List<RouteCandidate> candidates = List.of(
                RouteCandidate.of("openai",    "gpt-4o-mini",  1),
                RouteCandidate.of("anthropic", "claude-haiku", 1));

        RoutingDecision decision = strategy.select(CTX, candidates);

        // anthropic is untouched, so it has the full ceiling of headroom; openai has 15k less.
        assertThat(decision.candidate().providerName()).isEqualTo("anthropic");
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
