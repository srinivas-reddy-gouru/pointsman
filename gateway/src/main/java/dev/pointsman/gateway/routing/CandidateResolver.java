package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Resolves a requested model name to a configured <b>model group</b> — its candidate deployments and
 * the strategy that chooses between them.
 *
 * <p>If the model is <em>not</em> a configured group, {@link #resolve} returns empty, and
 * {@link ModelRouter} takes the legacy provider-by-rules path unchanged. This is what lets the new
 * strategy-ladder routing be purely additive: existing single-provider behaviour is preserved exactly,
 * and group routing applies only to models an operator has explicitly grouped.
 *
 * <p>The {@link #resolve(String, Map, String)} overload additionally evaluates the group's {@code when:}
 * SpEL condition (see {@link WhenExpressionEvaluator}) — returning empty if the condition does not
 * match so the request falls through to the provider-by-rules fallback.
 */
@Component
public class CandidateResolver {

    private final RoutingProperties properties;
    private final WhenExpressionEvaluator whenEvaluator;
    /** Reverse of the {@code downgrade-to} chain: tier → the tier directly above it (more capable). */
    private final Map<String, String> escalateTo;

    public CandidateResolver(RoutingProperties properties, WhenExpressionEvaluator whenEvaluator) {
        this.properties    = properties;
        this.whenEvaluator = whenEvaluator;
        Map<String, String> up = new HashMap<>();
        properties.groups().forEach((name, group) -> {
            if (group.downgradeTo() != null && !group.downgradeTo().isBlank()) {
                up.putIfAbsent(group.downgradeTo(), name);   // the group that downgrades to X sits above X
            }
        });
        this.escalateTo = Map.copyOf(up);
    }

    /**
     * The resolved group: name, ordered candidate deployments, strategy name, downgrade target, and the
     * {@code description} text (used for semantic routing and diagnostics).
     */
    public record ResolvedGroup(
            String name,
            List<RouteCandidate> candidates,
            String strategyName,
            String downgradeTo,
            String description,
            boolean learnedWeights,  // R5: bandit-as-advisor flag, rides from the group config
            boolean sessionAffinity, // keep a conversation on its provider; rides the same way
            boolean concrete         // 16 Oct 2026: a single concrete model (no configured group) - the direct route
    ) {
        public ResolvedGroup(String name, List<RouteCandidate> candidates, String strategyName,
                             String downgradeTo, String description, boolean learnedWeights, boolean sessionAffinity) {
            this(name, candidates, strategyName, downgradeTo, description, learnedWeights, sessionAffinity, false);
        }

        public ResolvedGroup(String name, List<RouteCandidate> candidates, String strategyName,
                             String downgradeTo, String description) {
            this(name, candidates, strategyName, downgradeTo, description, false, false);
        }

        public ResolvedGroup(String name, List<RouteCandidate> candidates, String strategyName,
                             String downgradeTo, String description, boolean learnedWeights) {
            this(name, candidates, strategyName, downgradeTo, description, learnedWeights, false);
        }
    }

    /**
     * Returns the model group for {@code requestedModel} without evaluating any {@code when:} condition.
     * Used on the tier-downgrade / escalation path where the group is selected by the router itself.
     */
    public Optional<ResolvedGroup> resolve(String requestedModel) {
        return resolveInternal(requestedModel, null, null, null);
    }

    /**
     * Returns the model group for {@code requestedModel}, evaluating its {@code when:} SpEL condition
     * against the current request context. Returns empty when:
     * <ul>
     *   <li>the model is not a configured group, or</li>
     *   <li>the group has no candidates, or</li>
     *   <li>the group's {@code when:} expression evaluates to {@code false}.</li>
     * </ul>
     */
    public Optional<ResolvedGroup> resolve(String requestedModel,
                                           Map<String, String> requestHeaders,
                                           String tenantId) {
        return resolveInternal(requestedModel, requestHeaders, tenantId, requestedModel);
    }

    /**
     * The next more-capable tier above {@code groupName} — the reverse of {@code downgrade-to}, used to
     * <em>escalate</em> when a tier has no model capable of the request. Empty if the group is at the top
     * of the chain (or unknown).
     */
    public Optional<ResolvedGroup> escalationTarget(String groupName) {
        String up = escalateTo.get(groupName);
        return up == null ? Optional.empty() : resolve(up);   // escalation skips when: check
    }

    /**
     * All groups that have a non-blank {@code description} field — these are the candidates for
     * semantic routing (see {@link SemanticGroupRouter}).
     */
    public Map<String, String> groupDescriptions() {
        Map<String, String> descriptions = new HashMap<>();
        properties.groups().forEach((name, group) -> {
            if (group.description() != null && !group.description().isBlank()) {
                descriptions.put(name, group.description());
            }
        });
        return Map.copyOf(descriptions);
    }

    // ── Internal ─────────────────────────────────────────────────────────────────

    private Optional<ResolvedGroup> resolveInternal(String requestedModel,
                                                     Map<String, String> headers,
                                                     String tenantId,
                                                     String modelForWhen) {
        if (requestedModel == null) {
            return Optional.empty();
        }
        RoutingProperties.ModelGroup group = properties.groups().get(requestedModel);
        if (group == null || group.candidates() == null || group.candidates().isEmpty()) {
            return Optional.empty();
        }
        // Evaluate the when: condition only when headers/tenantId context was supplied
        if (headers != null && !whenEvaluator.matches(group.when(), headers, tenantId, modelForWhen)) {
            return Optional.empty();
        }
        List<RouteCandidate> candidates = group.candidates().stream()
                .map(c -> RouteCandidate.of(c.provider(), c.model(), c.weight() == null ? 1 : c.weight()))
                .toList();
        return Optional.of(new ResolvedGroup(requestedModel, candidates, group.strategy(),
                group.downgradeTo(), group.description(), group.learnedWeightsEnabled(),
                group.sessionAffinityEnabled()));
    }
}
