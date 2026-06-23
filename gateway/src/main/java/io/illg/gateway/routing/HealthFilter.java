package io.illg.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.illg.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Health filter (cooldown): drops candidates whose provider circuit breaker is OPEN, so the strategy
 * only picks — and the fallback chain only contains — deployments that are currently up. HALF_OPEN
 * passes so recovery can be tried; the breaker half-opens on its own after the wait duration, returning
 * a cooled-down candidate to the set automatically.
 *
 * <p>Breakers are keyed per <em>provider</em> today, so this filters at provider granularity
 * (per-deployment breakers are a later refinement). If <em>every</em> candidate is cooling down it
 * degrades gracefully to the full set — better to attempt (half-open trial / last-ditch) than to fail a
 * request with no candidates at all.
 */
@Component
public class HealthFilter implements RouteFilter {

    private static final Logger log = LoggerFactory.getLogger(HealthFilter.class);

    private final CircuitBreakerRegistry cbRegistry;

    public HealthFilter(CircuitBreakerRegistry cbRegistry) {
        this.cbRegistry = cbRegistry;
    }

    @Override
    public String name() {
        return "health";
    }

    @Override
    public int order() {
        return 30;
    }

    @Override
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {
        List<RouteCandidate> healthy = candidates.stream()
                .filter(c -> !isBreakerOpen(c.providerName()))
                .toList();
        if (healthy.isEmpty()) {
            return candidates;   // all cooling down — degrade to the full set rather than fail with none
        }
        if (healthy.size() < candidates.size()) {
            log.info("[group '{}'] health filter: {}/{} candidates healthy (others cooling down)",
                    context.groupName(), healthy.size(), candidates.size());
        }
        return healthy;
    }

    /** True when the provider's breaker is OPEN / FORCED_OPEN; HALF_OPEN passes so recovery can be tried. */
    private boolean isBreakerOpen(String providerName) {
        CircuitBreaker.State state = cbRegistry.circuitBreaker(providerName).getState();
        return state == CircuitBreaker.State.OPEN || state == CircuitBreaker.State.FORCED_OPEN;
    }
}
