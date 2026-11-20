package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.routing.ProviderHealthRegistry;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Selects the candidate with the most outbound token-per-minute (TPM) headroom, read from
 * {@link ProviderHealthRegistry}.
 *
 * <p>Intended for groups that span multiple providers with different quota limits: when one provider
 * is saturating its TPM cap, this strategy automatically shifts traffic to the provider with the most
 * capacity — without waiting for a 429 to trigger the circuit breaker.
 *
 * <p>This is the strategy {@code routing.yml} advertises as {@code usage}.
 *
 * <h2>Strategy</h2>
 * <p>Ranks candidates by {@link ProviderHealthRegistry#tpmHeadroom} descending - the one
 * with the most remaining room IN TOKENS wins. Ties keep the earlier
 * (higher-priority) candidate, so with nothing to choose between them it behaves like
 * {@code priority}.
 *
 * <p><b>It used to rank by raw {@code getCurrentTpm} ascending</b>, which is least observed
 * throughput and not headroom at all: a provider with a 10M limit running at 500k ranked worse
 * than one with a 10k limit sitting idle, so traffic went to the smaller pipe for being quieter.
 * Absolute headroom is the routing quantity: a fraction answers "who is closest to throttling",
 * which is a health question, and ranking by it would keep choosing a tiny idle provider for being
 * proportionally empty and throttle it within a handful of requests.
 *
 * <h2>No-limit providers</h2>
 * <p>A provider with no declared limit has INFINITE headroom and is preferred. The old javadoc
 * claimed it "reports 0 TPM and always ranks best", which was wrong twice over -
 * {@code getCurrentTpm} returns the tally whether or not a limit is configured, so an unlimited
 * provider carrying traffic ranked WORSE than a throttled idle one. Infinite is the honest reading
 * of an undeclared ceiling and matches what {@code isAvailable} already answers.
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
        // MOST headroom wins. Ranking by raw getCurrentTpm ascending - which this did - is "least
        // observed throughput", and that sends traffic to the smaller pipe precisely because it is
        // quieter. Ties keep the earlier (higher-priority) candidate: max() with a strict
        // comparator returns the LAST maximum, so the list is reduced explicitly instead.
        RouteCandidate best = candidates.get(0);
        double most = healthRegistry.tpmHeadroom(best.providerName());
        for (RouteCandidate candidate : candidates) {
            double headroom = healthRegistry.tpmHeadroom(candidate.providerName());
            if (headroom > most) {   // strict: ties keep the earlier candidate
                most = headroom;
                best = candidate;
            }
        }
        return RoutingDecision.of(best, NAME);
    }
}
