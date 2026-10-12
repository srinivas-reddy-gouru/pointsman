package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.registry.GenerationScope;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Resolves the {@link GenerationScope} of a route key on a pinned snapshot (campaign 73, Review 72 F1): a model id or
 * alias is its own member; a group or tier contributes EVERY configured candidate (a superset of what conditional rules
 * may narrow it to, so any member's change changes the key). A name that is neither has no members and an empty
 * identity, and then only setting-free answers publish.
 */
@Component
public class GenerationScopes {

    private final CandidateResolver candidates;

    public GenerationScopes(CandidateResolver candidates) {
        this.candidates = candidates;
    }

    public GenerationScope of(String routeKey, RegistrySnapshot pinned) {
        if (pinned == null || routeKey == null) {
            return GenerationScope.NONE;
        }
        List<String> members = new ArrayList<>();
        if (pinned.entry(routeKey) != null) {
            members.add(routeKey);
        } else {
            candidates.resolve(routeKey).ifPresent(group -> group.candidates().forEach(c -> members.add(c.model())));
        }
        return GenerationScope.of(pinned, members);
    }
}
