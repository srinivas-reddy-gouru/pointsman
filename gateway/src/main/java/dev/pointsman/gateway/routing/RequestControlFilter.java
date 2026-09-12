package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.RequestControls;
import dev.pointsman.gateway.exception.UnsupportedRequestControlException;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Fallback eligibility for request controls (September 2026 review, G06, ruling R5): a
 * candidate whose adapter cannot forward a control this request carries is removed BEFORE the
 * ladder, so the primary is never attempted against it and a same-tier or tier-up hop never lands
 * on it. Without this the refusal fired inside the adapter's prompt build at attempt time: a
 * caller whose OpenAI-compatible primary failed over to a claude row was told "the anthropic
 * adapter cannot forward seed" although its own model honoured seed, and on the streaming path
 * that arrived in-band on a 200. When the filter would remove every candidate, the request is
 * refused here with a 400 naming the control and the adapters, the same envelope the door uses.
 *
 * <p>Order 12: correctness, after capability and constraint (10) and before quota (25) and
 * health (30). Reads each adapter's
 * own declaration ({@link LlmProvider#unsupportedRequestControls}); a row-backed provider has
 * no bean here and is unconstrained, which is right for the OpenAI-compatible adapter.
 */
@Component
public class RequestControlFilter implements RouteFilter {

    private static final Logger log = LoggerFactory.getLogger(RequestControlFilter.class);

    private final Map<String, Set<String>> unsupportedByProvider;

    public RequestControlFilter(List<LlmProvider> providers) {
        this.unsupportedByProvider = providers.stream()
                .filter(p -> !p.unsupportedRequestControls().isEmpty())
                .collect(Collectors.toMap(LlmProvider::name, LlmProvider::unsupportedRequestControls,
                        (a, b) -> a));
    }

    @Override
    public String name() {
        return "request-controls";
    }

    @Override
    public int order() {
        return 12;
    }

    @Override
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {
        if (context.request() == null || unsupportedByProvider.isEmpty()) {
            return candidates;
        }
        Set<String> carried = RequestControls.burdens(context.request());
        if (carried.isEmpty()) {
            return candidates;
        }
        Function<RouteCandidate, Set<String>> blockedBy = c -> {
            Set<String> unsupported = unsupportedByProvider.getOrDefault(c.providerName(), Set.of());
            Set<String> hit = new TreeSet<>(carried);
            hit.retainAll(unsupported);
            return hit;
        };
        List<RouteCandidate> eligible = candidates.stream()
                .filter(c -> blockedBy.apply(c).isEmpty())
                .toList();
        if (eligible.isEmpty() && !candidates.isEmpty()) {
            RouteCandidate first = candidates.get(0);
            String field = blockedBy.apply(first).iterator().next();
            String adapters = candidates.stream().map(RouteCandidate::providerName).distinct()
                    .sorted().collect(Collectors.joining(", "));
            throw UnsupportedRequestControlException.forAdapter(field, adapters);
        }
        if (eligible.size() == candidates.size()) {
            return candidates;   // nothing removed: the set, untouched
        }
        log.info("[group '{}'] request-control filter: {}/{} candidates can forward {}",
                context.groupName(), eligible.size(), candidates.size(), carried);
        return eligible;
    }
}
