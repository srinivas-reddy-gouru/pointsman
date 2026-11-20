package dev.pointsman.gateway.routing.strategy;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic rotation: successive requests go to successive candidates in turn.
 *
 * <h2>One counter PER GROUP, not one per bean</h2>
 * This strategy is a singleton, so a single shared counter was shared by every group that
 * configured {@code round-robin} - and two groups drawing from one sequence interleave. With
 * groups A and B both rotating over two candidates, the arrival order A B A B advances the shared
 * counter 0 1 2 3, so A sees indices 0 and 2 (both candidate 0) while B sees 1 and 3 (both
 * candidate 1). Each group's rotation is then decided by the OTHER group's traffic rather than its
 * own, which is uneven in exactly the way round-robin exists to avoid, and it makes the split
 * depend on interleaving that varies run to run.
 *
 * <p>Keying by group also makes the rotation REPRODUCIBLE. A fresh instance starts every group at
 * index 0, so the same request sequence produces the same assignment; under the shared counter a
 * group's starting phase depended on how much unrelated traffic had passed since boot.
 *
 * <p><b>Bounded by construction.</b> The key is the RESOLVED group name from
 * {@link RoutingContext#groupName()}, which comes from operator configuration - a configured group,
 * a tier the downgrade chain walked to, or a semantically-selected group - never from a
 * caller-supplied string. A caller's unknown model does not reach here at all: it resolves to a
 * synthetic single-candidate group whose strategy is {@code priority}. So the map is sized by the
 * config file, and a cursor is two words. This is the same shape, and the same reasoning, as
 * {@code ProviderCredentialPool}'s per-deployment cursors.
 *
 * <p>{@code Math.floorMod} keeps the index valid as candidate lists vary in size between requests -
 * the filter chain runs before selection, so the same group can present three candidates on one
 * request and two on the next.
 *
 * <h2>What it still does badly</h2>
 * Rotation is even over ATTEMPTS, not over load: it counts requests, not the work in them, so a
 * group whose candidates have very different throughput still rotates evenly into the slower one.
 * That is what {@code least-busy} is for. See {@code docs/routing-strategies.md}.
 */
@Component
public class RoundRobinStrategy implements RoutingStrategy {

    public static final String NAME = "round-robin";

    private final ConcurrentHashMap<String, AtomicInteger> cursors = new ConcurrentHashMap<>();

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        // A null group cannot happen through the router (the record defaults it to the requested
        // model), but a hand-built context in a fixture can carry one - bucket those together
        // rather than throwing, since this strategy must never break a request.
        String group = context == null || context.groupName() == null ? "" : context.groupName();
        int index = Math.floorMod(
                cursors.computeIfAbsent(group, k -> new AtomicInteger()).getAndIncrement(),
                candidates.size());
        return RoutingDecision.of(candidates.get(index), NAME);
    }
}
