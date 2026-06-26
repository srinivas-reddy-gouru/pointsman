package io.illg.gateway.routing.strategy;

/**
 * The per-request information a {@link RoutingStrategy} may use to choose a deployment.
 *
 * <p>Carries the requested (logical) model, the resolved tenant, and the HTTP request headers.
 * The headers are the extension point for the {@code when:} SpEL conditional routing feature —
 * they are forwarded to {@link io.illg.gateway.routing.WhenExpressionEvaluator} so YAML
 * conditions can gate on arbitrary HTTP headers (e.g. {@code #headers['x-priority'] == 'high'}).
 *
 * <p>For the contextual bandit (LinUCB, Week 9): request features such as task type, prompt
 * length, and complexity will be added here so the strategy can route differently per request
 * without changing the strategy interface.
 *
 * @param requestedModel   the logical model / group name from the request
 * @param tenantId         the resolved tenant ({@code "_anon"} when auth is disabled)
 * @param requestHeaders   HTTP request headers (lower-cased); never {@code null}, may be empty
 */
public record RoutingContext(String requestedModel, String tenantId, java.util.Map<String, String> requestHeaders) {

    public static RoutingContext of(String requestedModel, String tenantId) {
        return new RoutingContext(requestedModel, tenantId == null ? "_anon" : tenantId, java.util.Map.of());
    }

    public static RoutingContext of(String requestedModel, String tenantId,
                                    java.util.Map<String, String> headers) {
        return new RoutingContext(
                requestedModel,
                tenantId == null ? "_anon" : tenantId,
                headers == null ? java.util.Map.of() : java.util.Map.copyOf(headers));
    }
}
