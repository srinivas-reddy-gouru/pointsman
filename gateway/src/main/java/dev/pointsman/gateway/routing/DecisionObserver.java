package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;

import java.util.List;

/**
 * Sees a routing decision AFTER it is final and may only record. It cannot change the decision, the candidates or the
 * request; an exception it throws is contained by the router. Used for decision-only observation of quality-guarded
 * routing on groups that do not use it (S6).
 */
public interface DecisionObserver {

    void observe(String group, List<RouteCandidate> candidates, RoutingDecision served, ChatCompletionRequest request,
                 String tenant, String taskTypeHint);
}
