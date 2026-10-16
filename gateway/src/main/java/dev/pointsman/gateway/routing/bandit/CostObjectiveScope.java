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
 * candidate models, and to tell the decision log that the action was sampled (no deterministic propensity).
 *
 * @param scope           the sampler's state key: {@code group|<tenant>|<group>}
 * @param candidateModels the group members the choice was made among (every observation discounts these)
 * @param tenant          the request's tenant, so the decision log attributes the row to it (null = anonymous)
 */
public record CostObjectiveScope(String scope, List<String> candidateModels, String tenant) implements RouteConstraint {

    public static final String LABEL = "bandit-cost";

    /** Pre-attribution shape: no tenant on the logged row. */
    public CostObjectiveScope(String scope, List<String> candidateModels) {
        this(scope, candidateModels, null);
    }

    @Override
    public String loggedTenant() {
        return tenant;
    }

    public static String scopeOf(String tenant, String group) {
        return "group|" + (tenant == null ? "_anon" : tenant) + "|" + group;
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
        r.put("v", "bandit-cost-v1");
        r.put("objective", "cost");
        r.put("candidates", candidateModels);
        r.put("propensity_kind", "unknown_marginal");
        return r;
    }
}
