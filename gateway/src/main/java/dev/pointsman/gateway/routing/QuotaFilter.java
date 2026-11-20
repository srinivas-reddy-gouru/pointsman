package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Quota filter: drops candidates whose provider is at or above 90 % of its outbound TPM/RPM
 * limit, so the strategy only ever picks — and the fallback chain only ever contains — providers
 * that still have meaningful quota headroom.
 *
 * <p>Runs at order 25, after the budget filter (20) and before the circuit-breaker health
 * filter (30). The ordering matters: a provider that is over quota is a different failure mode
 * from one whose circuit breaker is open, and the two filters write different log messages so
 * operators can tell them apart.
 *
 * <p>Token estimation uses {@link RequestProfile} (character-count heuristic) — the same
 * estimate the budget pre-flight and context-window filter use, so there is no extra I/O.
 *
 * <p><b>Fail-open:</b> if every candidate is over quota, the full candidate list is returned
 * with a WARN rather than failing the request with no candidates. The circuit breaker or
 * provider error response will handle the inevitable 429 from whatever provider the strategy
 * picks, and the CooldownCache will suppress retries for 5 s afterward.
 */
@Component
public class QuotaFilter implements RouteFilter {

    private static final Logger log = LoggerFactory.getLogger(QuotaFilter.class);

    private final ProviderHealthRegistry healthRegistry;

    public QuotaFilter(ProviderHealthRegistry healthRegistry) {
        this.healthRegistry = healthRegistry;
    }

    @Override
    public String name() {
        return "quota";
    }

    @Override
    public int order() {
        return 25;
    }

    @Override
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {
        int estimatedTokens = context.request() != null
                ? RequestProfile.of(context.request()).estimatedTokens()
                : 1;

        List<RouteCandidate> available = candidates.stream()
                .filter(c -> healthRegistry.isAvailable(c.providerName(), estimatedTokens))
                .toList();

        if (available.isEmpty()) {
            log.warn("[group '{}'] quota filter: all {} candidates near outbound limit "
                            + "(estimated {} tokens) — using full list as fallback",
                    context.groupName(), candidates.size(), estimatedTokens);
            return candidates;
        }
        if (available.size() < candidates.size()) {
            log.info("[group '{}'] quota filter: {}/{} candidates have headroom "
                            + "(estimated {} tokens)",
                    context.groupName(), available.size(), candidates.size(), estimatedTokens);
        }
        return available;
    }
}
