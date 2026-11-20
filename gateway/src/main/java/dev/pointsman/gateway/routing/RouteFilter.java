package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;

import java.util.List;

/**
 * A pluggable stage that narrows the candidate set before a strategy chooses — capability, budget,
 * health, and whatever you add next. This is the routing pipeline's plug-and-play seam, mirroring
 * {@link dev.pointsman.gateway.routing.strategy.RoutingStrategy}: add a filter by creating one
 * {@code @Component}; the {@link RouteFilterChain} discovers, orders, and applies it. {@code ModelRouter}
 * never changes, and you test only the new filter.
 *
 * <h2>Contract</h2>
 * <ul>
 *   <li>Return a subset (possibly all, possibly fewer) of {@code candidates}, preserving order; never {@code null}.</li>
 *   <li>May throw a {@link dev.pointsman.gateway.exception.GatewayException} to reject the request outright
 *       (e.g. 422 no capable model, 402 all over budget).</li>
 * </ul>
 */
public interface RouteFilter {

    /** Stable name for configuration ({@code pointsman.routing.disabled-filters}) and logs. */
    String name();

    /** Lower runs first. Convention: capability/correctness (10) → budget (20) → health (30). */
    default int order() {
        return 100;
    }

    List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context);
}
