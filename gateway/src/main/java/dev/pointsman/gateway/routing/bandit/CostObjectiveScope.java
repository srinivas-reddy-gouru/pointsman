package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RouteConstraint;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rides a {@code strategy: bandit, objective: cost} decision so the controller can tell the cost sampler, at the
 * request's terminal exit, what the request's attempts cost and which of them failed.
 *
 * <p>It restricts NOTHING: {@link #permits} is always true, so the fallback ladder, affinity and family preference behave
 * exactly as for any bandit group. It exists only to carry the sampler's scope (tenant and group) and the group's
 * candidate ARMS, and to tell the decision log that the action was sampled (no deterministic propensity).
 *
 * @param scope      the sampler's state key: {@code group|<tenant>|<group>}
 * @param candidates the group members (provider and model) the choice was made among; every observation discounts these,
 *                   and only these are observed (review 17 Oct 2026, F2: arms, not model names, so the same model behind
 *                   two providers is two members)
 * @param tenant     the request's tenant, so the decision log attributes the row to it (null = anonymous)
 */
public record CostObjectiveScope(String scope, List<RouteCandidate> candidates, String tenant) implements RouteConstraint {

    public static final String LABEL = "bandit-cost";

    public CostObjectiveScope {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    /** Pre-attribution shape: no tenant on the logged row. */
    public CostObjectiveScope(String scope, List<RouteCandidate> candidates) {
        this(scope, candidates, null);
    }

    @Override
    public String loggedTenant() {
        return tenant;
    }

    public static String scopeOf(String tenant, String group) {
        return "group|" + (tenant == null ? "_anon" : tenant) + "|" + group;
    }

    /** The member with this arm id, or null when the arm is not one the choice was made among. */
    public RouteCandidate member(String armId) {
        if (armId == null) {
            return null;
        }
        for (RouteCandidate c : candidates) {
            if (armId.equals(c.id())) {
                return c;
            }
        }
        return null;
    }

    @Override
    public boolean permits(RouteCandidate candidate) {
        return true;
    }

    @Override
    public String label() {
        return LABEL;
    }

    /** A posterior draw: the marginal action probability is not known. */
    @Override
    public Double loggedPropensity(RoutingDecision decision) {
        return null;
    }

    @Override
    public Map<String, Object> decisionRecord(RoutingDecision decision) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("v", "bandit-cost-v2");
        r.put("objective", "cost");
        r.put("candidates", candidates.stream().map(RouteCandidate::id).toList());
        r.put("propensity_kind", "unknown_marginal");
        return r;
    }
}
