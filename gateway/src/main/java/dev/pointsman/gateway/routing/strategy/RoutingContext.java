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
 * @param taskType         the caller's validated {@code X-Task-Type} hint; {@code null} means no
 *                         hint and the bandit strategies fall back to the regex classifier. The
 *                         value is already vocabulary-checked at the door
 *                         ({@code TaskTypeClassifier.parseHint}) - a strategy never re-validates
 */
public record RoutingContext(
        String requestedModel,
        String tenantId,
        Map<String, String> requestHeaders,
        List<ChatMessage> messages,
        String taskType) {

    public static RoutingContext of(String requestedModel, String tenantId) {
        return new RoutingContext(
                requestedModel, tenantId == null ? "_anon" : tenantId, Map.of(), null, null);
    }

    public static RoutingContext of(String requestedModel, String tenantId,
                                    Map<String, String> headers) {
        return new RoutingContext(
                requestedModel,
                tenantId == null ? "_anon" : tenantId,
                headers == null ? Map.of() : Map.copyOf(headers),
                null, null);
    }

    public static RoutingContext of(String requestedModel, String tenantId,
                                    List<ChatMessage> messages) {
        return of(requestedModel, tenantId, messages, null);
    }

    /** Factory used by {@link dev.pointsman.gateway.routing.ModelRouter} when routing a real request. */
    public static RoutingContext of(String requestedModel, String tenantId,
                                    List<ChatMessage> messages, String taskType) {
        return new RoutingContext(
                requestedModel,
                tenantId == null ? "_anon" : tenantId,
                Map.of(),
                messages == null ? null : List.copyOf(messages),
                taskType);
    }
}
