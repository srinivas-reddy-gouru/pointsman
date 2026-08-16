package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.api.dto.ChatMessage;

import java.util.List;
import java.util.Map;

/**
 * The per-request information a {@link RoutingStrategy} may use to choose a deployment.
 *
 * <p>Carries the requested (logical) model, the resolved tenant, the HTTP request headers,
 * and the conversation messages. Headers are the extension point for the {@code when:} SpEL
 * conditional routing feature. Messages are available to the bandit strategy for task-type
 * classification (Week 8) and will be used for contextual feature extraction in Week 9 (LinUCB).
 *
 * @param requestedModel   the logical model / group name from the request
 * @param tenantId         the resolved tenant ({@code "_anon"} when auth is disabled)
 * @param requestHeaders   HTTP request headers (lower-cased); never {@code null}, may be empty
 * @param messages         conversation messages; {@code null} for static strategies that ignore them
 */
public record RoutingContext(
        String requestedModel,
        String tenantId,
        Map<String, String> requestHeaders,
        List<ChatMessage> messages) {

    public static RoutingContext of(String requestedModel, String tenantId) {
        return new RoutingContext(
                requestedModel, tenantId == null ? "_anon" : tenantId, Map.of(), null);
    }

    public static RoutingContext of(String requestedModel, String tenantId,
                                    Map<String, String> headers) {
        return new RoutingContext(
                requestedModel,
                tenantId == null ? "_anon" : tenantId,
                headers == null ? Map.of() : Map.copyOf(headers),
                null);
    }

    /** Factory used by {@link dev.pointsman.gateway.routing.ModelRouter} when routing a real request. */
    public static RoutingContext of(String requestedModel, String tenantId,
                                    List<ChatMessage> messages) {
        return new RoutingContext(
                requestedModel,
                tenantId == null ? "_anon" : tenantId,
                Map.of(),
                messages == null ? null : List.copyOf(messages));
    }
}
