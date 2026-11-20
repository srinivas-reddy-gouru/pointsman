package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.routing.jev.JevAssessment;

import java.util.List;
import java.util.Map;

/**
 * The per-request information a {@link RoutingStrategy} may use to choose a deployment.
 *
 * <p>Carries the requested (logical) model, the resolved tenant, the HTTP request headers,
 * and the conversation messages. Headers are the extension point for the {@code when:} SpEL
 * conditional routing feature. Messages are available to the bandit strategies for task-type
 * classification and, in the contextual sampler ({@code LinTSStrategy} - Linear Thompson
 * Sampling, not LinUCB), for feature extraction (task type plus log prompt tokens).
 *
 * @param requestedModel   the logical model / group name from the request
 * @param tenantId         the resolved tenant ({@code "_anon"} when auth is disabled)
 * @param requestHeaders   HTTP request headers (lower-cased); never {@code null}, may be empty
 * @param messages         conversation messages; {@code null} for static strategies that ignore them
 * @param taskType         the caller's validated {@code X-Task-Type} hint; {@code null} means no
 *                         hint and the bandit strategies fall back to the regex classifier. The
 *                         value is already vocabulary-checked at the door
 *                         ({@code TaskTypeClassifier.parseHint}) - a strategy never re-validates
 * @param groupName        the RESOLVED group this request is routing within, which is not always
 *                         {@link #requestedModel}: the semantic path resolves a group from a blank
 *                         model, and the tier-downgrade path routes within a group the caller never
 *                         named. A strategy that keeps per-group state must key on THIS. Defaults
 *                         to {@code requestedModel} when null, so every pre-existing factory keeps
 *                         meaning exactly what it meant
 * @param jevMemo          optional request-owned Jev assessment shared across tier decisions
 * @param pinnedRegistry   the registry snapshot the request was ADMITTED under (campaign 73, Review 72 F2): a
 *                         strategy that judges registry rows (quality-guarded) must judge THIS one, the same snapshot
 *                         every attempt is bound to; null outside the request path (fixtures, explain)
 */
public record RoutingContext(
        String requestedModel,
        String tenantId,
        Map<String, String> requestHeaders,
        List<ChatMessage> messages,
        String taskType,
        String groupName,
        JevAssessment.Memo jevMemo,
        dev.pointsman.gateway.registry.RegistrySnapshot pinnedRegistry) {

    public RoutingContext {
        groupName = groupName == null ? requestedModel : groupName;
    }

    /** Pre-campaign-73 shape: no pinned snapshot (strategies fall back to the live registry). */
    public RoutingContext(String requestedModel, String tenantId, Map<String, String> requestHeaders,
                          List<ChatMessage> messages, String taskType, String groupName, JevAssessment.Memo jevMemo) {
        this(requestedModel, tenantId, requestHeaders, messages, taskType, groupName, jevMemo, null);
    }

    /** Compatibility constructor for callers that do not share remote assessments across tiers. */
    public RoutingContext(String requestedModel, String tenantId, Map<String, String> requestHeaders,
                          List<ChatMessage> messages, String taskType, String groupName) {
        this(requestedModel, tenantId, requestHeaders, messages, taskType, groupName, null);
    }

    /** Pre-group shape: the group is the requested model, which is true on the ordinary path. */
    public RoutingContext(String requestedModel, String tenantId, Map<String, String> requestHeaders,
                          List<ChatMessage> messages, String taskType) {
        this(requestedModel, tenantId, requestHeaders, messages, taskType, null);
    }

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

    public static RoutingContext of(String requestedModel, String tenantId,
                                    List<ChatMessage> messages, String taskType) {
        return of(requestedModel, tenantId, messages, taskType, null);
    }

    /** Factory used by {@link dev.pointsman.gateway.routing.ModelRouter} when routing a real
     *  request: the RESOLVED group is passed explicitly, because it is not always the requested
     *  model and a strategy holding per-group state needs the real one. */
    public static RoutingContext of(String requestedModel, String tenantId,
                                    List<ChatMessage> messages, String taskType, String groupName) {
        return of(requestedModel, tenantId, messages, taskType, groupName, null);
    }

    public static RoutingContext of(String requestedModel, String tenantId,
                                    List<ChatMessage> messages, String taskType, String groupName,
                                    JevAssessment.Memo memo) {
        return of(requestedModel, tenantId, messages, taskType, groupName, memo, null);
    }

    /** The request-path factory: as above, carrying the admitted snapshot (campaign 73). */
    public static RoutingContext of(String requestedModel, String tenantId,
                                    List<ChatMessage> messages, String taskType, String groupName,
                                    JevAssessment.Memo memo,
                                    dev.pointsman.gateway.registry.RegistrySnapshot pinned) {
        return new RoutingContext(
                requestedModel,
                tenantId == null ? "_anon" : tenantId,
                Map.of(),
                messages == null ? null : List.copyOf(messages),
                taskType,
                groupName, memo, pinned);
    }
}
