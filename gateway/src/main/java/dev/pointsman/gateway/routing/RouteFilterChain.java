package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Applies the {@link RouteFilter} chain in order — the plug-and-play registry for routing filters,
 * mirroring {@code RoutingStrategyRegistry}. Every {@code RouteFilter} bean is auto-discovered; those
 * named in {@code pointsman.routing.disabled-filters} (comma-separated) are skipped; the rest run sorted by
 * {@link RouteFilter#order()}. Adding, removing, reordering, or disabling a filter needs no change here
 * or in {@code ModelRouter}.
 */
@Component
public class RouteFilterChain {

    private static final Logger log = LoggerFactory.getLogger(RouteFilterChain.class);

    private final List<RouteFilter> filters;

    public RouteFilterChain(List<RouteFilter> filters,
                            @Value("${pointsman.routing.disabled-filters:}") String disabledCsv) {
        Set<String> disabled = Arrays.stream(disabledCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        this.filters = filters.stream()
                .filter(f -> !disabled.contains(f.name()))
                .sorted(Comparator.comparingInt(RouteFilter::order))
                .toList();
        log.info("Route filter chain: {}{}", activeFilters(),
                disabled.isEmpty() ? "" : " (disabled: " + disabled + ")");
    }

    /** Runs every enabled filter in order; a filter may narrow the set or throw to reject the request. */
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {
        List<RouteCandidate> result = candidates;
        for (RouteFilter filter : filters) {
            result = filter.apply(result, context);
        }
        return result;
    }

    /** The active filter names, in run order — for diagnostics and tests. */
    public List<String> activeFilters() {
        return filters.stream().map(RouteFilter::name).toList();
    }
}
