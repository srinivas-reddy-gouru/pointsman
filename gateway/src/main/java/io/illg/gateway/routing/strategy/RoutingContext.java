package io.illg.gateway.routing.strategy;

/**
 * The per-request information a {@link RoutingStrategy} may use to choose a deployment.
 *
 * <p>Today it carries the requested (logical) model and the tenant. It is the extension point for the
 * <em>contextual</em> bandit (LinUCB): request features such as task type, prompt length, and
 * complexity will be added here so the strategy can route differently per request without changing the
 * strategy interface.
 *
 * @param requestedModel the logical model / group name from the request
 * @param tenantId       the resolved tenant ({@code "_anon"} when auth is disabled), for per-tenant
 *                       learning and scoping
 */
public record RoutingContext(String requestedModel, String tenantId) {

    public static RoutingContext of(String requestedModel, String tenantId) {
        return new RoutingContext(requestedModel, tenantId == null ? "_anon" : tenantId);
    }
}
