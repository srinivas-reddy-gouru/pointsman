package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RouteConstraint;

/**
 * Rides the decision of a request routed to ONE concrete model when {@code pointsman.bandit.learn-from-direct: observe},
 * so the controller can, at the request's terminal exit, teach every bandit group containing that model what it cost
 * ({@link DirectRequestLearning}). It restricts nothing ({@link #permits} is always true) and changes no choice: a direct
 * request is served exactly as without it.
 *
 * @param tenant       the request's tenant (the learner's key and the cost sampler's scope are per tenant)
 * @param taskType     the validated {@code X-Task-Type} hint, else the classifier's guess (the learner's key)
 * @param promptTokens the decision-time prompt estimate (the cost sampler's list-price estimate)
 */
public record DirectObservationScope(String tenant, String taskType, int promptTokens) implements RouteConstraint {

    public static final String LABEL = "direct-observation";

    @Override
    public boolean permits(RouteCandidate candidate) {
        return true;
    }

    @Override
    public String label() {
        return LABEL;
    }
}
