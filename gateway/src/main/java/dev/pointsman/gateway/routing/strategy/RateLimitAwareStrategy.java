package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.routing.ProviderHealthRegistry;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/**
 * Selects the candidate with the most outbound token-per-minute (TPM) headroom, read from
 * {@link ProviderHealthRegistry}.
 *
 * <p>Intended for groups that span multiple providers with different quota limits: when one provider
 * is saturating its TPM cap, this strategy automatically shifts traffic to the provider with the most
 * capacity — without waiting for a 429 to trigger the circuit breaker.
 *
 * <h2>Strategy</h2>
 * <p>Ranks candidates by {@link ProviderHealthRegistry#getCurrentTpm} in ascending order — the one
 * with the <em>lowest</em> current TPM has the most remaining headroom and is picked first.
 * Ties keep the earlier (higher-priority) candidate.
 *
 * <h2>No-limit providers</h2>
 * <p>A provider with no configured limits reports {@code 0} TPM from the registry, so it will always
 * rank lowest (best) — effectively making it the preferred candidate when all limits are unconfigured.
 * This is the safe default.
 */
@Component
public class RateLimitAwareStrategy implements RoutingStrategy {

    public static final String NAME = "rate-limit-aware";

    private final ProviderHealthRegistry healthRegistry;

    public RateLimitAwareStrategy(ProviderHealthRegistry healthRegistry) {
        this.healthRegistry = healthRegistry;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        RouteCandidate best = candidates.stream()
                .min(Comparator.comparingLong(c -> healthRegistry.getCurrentTpm(c.providerName())))
                .orElse(candidates.get(0));
        return RoutingDecision.of(best, NAME);
    }
}
