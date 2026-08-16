package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Health filter: drops candidates that are currently unavailable due to either a tripped circuit
 * breaker or an active rate-limit cooldown, so the strategy only picks — and the fallback chain
 * only contains — providers that are ready to accept traffic.
 *
 * <h2>Two independent signals</h2>
 * <ul>
 *   <li><b>Circuit breaker OPEN</b> — provider has failed repeatedly over the CB window
 *       (sustained degradation, minutes-scale). HALF_OPEN passes so the CB probe can fire.</li>
 *   <li><b>Rate-limit cooldown</b> — provider returned HTTP 429 within the last
 *       {@code pointsman.routing.cooldown-seconds} seconds (seconds-scale). Suppresses the
 *       thundering-herd of retries that follow a single rate-limit response. See
 *       {@link CooldownCache} for multi-instance Redis vs. local-fallback design.</li>
 * </ul>
 *
 * <p>If <em>every</em> candidate is unavailable the filter degrades gracefully to the full set
 * rather than failing the request with zero candidates — the strategy picks one, the provider
 * returns an error, and the existing fallback chain handles it.
 */
@Component
public class HealthFilter implements RouteFilter {

    private static final Logger log = LoggerFactory.getLogger(HealthFilter.class);

    private final CircuitBreakerRegistry cbRegistry;
    private final CooldownCache cooldownCache;

    public HealthFilter(CircuitBreakerRegistry cbRegistry, CooldownCache cooldownCache) {
        this.cbRegistry   = cbRegistry;
        this.cooldownCache = cooldownCache;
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
                .filter(c -> !isBreakerOpen(c.providerName())              // breaker stays per-PROVIDER (5xx)
                          && !cooldownCache.isOnCooldown(c.id()))          // cooldown per-DEPLOYMENT (429, REQ-S7-03)
                .toList();

        if (healthy.isEmpty()) {
            log.warn("[group '{}'] health filter: all {} candidates unavailable "
                            + "(circuit-open or rate-limit cooldown) — using full list as fallback",
                    context.groupName(), candidates.size());
            return candidates;
        }
        if (healthy.size() < candidates.size()) {
            log.info("[group '{}'] health filter: {}/{} candidates healthy",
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
