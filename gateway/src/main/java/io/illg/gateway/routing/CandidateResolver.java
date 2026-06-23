package io.illg.gateway.routing;

import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.routing.strategy.RouteCandidate;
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
 */
@Component
public class CandidateResolver {

    private final RoutingProperties properties;
    /** Reverse of the {@code downgrade-to} chain: tier → the tier directly above it (more capable). */
    private final Map<String, String> escalateTo;

    public CandidateResolver(RoutingProperties properties) {
        this.properties = properties;
        Map<String, String> up = new HashMap<>();
        properties.groups().forEach((name, group) -> {
            if (group.downgradeTo() != null && !group.downgradeTo().isBlank()) {
                up.putIfAbsent(group.downgradeTo(), name);   // the group that downgrades to X sits above X
            }
        });
        this.escalateTo = Map.copyOf(up);
    }

    /**
     * The resolved group: its name, the ordered candidate deployments, the strategy name to apply, and
     * the group to downgrade to when this one has no available candidate (or {@code null} for none).
     */
    public record ResolvedGroup(String name, List<RouteCandidate> candidates, String strategyName, String downgradeTo) {}

    /**
     * Returns the model group for {@code requestedModel}, or empty if it is not a configured group
     * (or the group has no candidates).
     */
    public Optional<ResolvedGroup> resolve(String requestedModel) {
        if (requestedModel == null) {
            return Optional.empty();
        }
        RoutingProperties.ModelGroup group = properties.groups().get(requestedModel);
        if (group == null || group.candidates() == null || group.candidates().isEmpty()) {
            return Optional.empty();
        }
        List<RouteCandidate> candidates = group.candidates().stream()
                .map(c -> RouteCandidate.of(c.provider(), c.model(), c.weight() == null ? 1 : c.weight()))
                .toList();
        return Optional.of(new ResolvedGroup(requestedModel, candidates, group.strategy(), group.downgradeTo()));
    }

    /**
     * The next more-capable tier above {@code groupName} — the reverse of {@code downgrade-to}, used to
     * <em>escalate</em> when a tier has no model capable of the request. Empty if the group is at the top
     * of the chain (or unknown).
     */
    public Optional<ResolvedGroup> escalationTarget(String groupName) {
        String up = escalateTo.get(groupName);
        return up == null ? Optional.empty() : resolve(up);
    }
}
