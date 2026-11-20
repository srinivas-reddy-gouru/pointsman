package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

import java.util.Optional;

/**
 * Unit-fixture {@link FallbackLadder}s (slice ②): spec defaults (max-attempts 5, tier-up/down on),
 * fresh always-healthy breaker/cooldown state. Pass the SAME {@link CandidateResolver} the router
 * uses so rungs 4–5 navigate the fixture's own tier chain.
 */
public final class TestLadders {

    private TestLadders() { }

    public static FallbackLadder ladder(CandidateResolver candidateResolver) {
        return ladder(candidateResolver, new CooldownCache(Optional.empty(), 5));
    }

    public static FallbackLadder ladder(CandidateResolver candidateResolver, CooldownCache cooldown) {
        return new FallbackLadder(candidateResolver, new DeploymentRegistry(),
                CircuitBreakerRegistry.ofDefaults(), cooldown,
                ProviderCredentialPool.deploymentOnly(cooldown), 5, true, true, 5);
    }
}
