package dev.pointsman.gateway.registry;

import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;

/**
 * The generation configuration a request's cached and shared work is identified by (campaign 73, Review 72 F1;
 * campaign 75, Review 74 F1 residual). Computed ONCE per request from the snapshot the request was ADMITTED under, and
 * passed unchanged to the exact lookup, the semantic lookup, the single-flight key, the store and the sharing check.
 *
 * <p>{@link #identity()} combines {@code gen/v3:}, {@link RegistryGenerationDigest} and the separate
 * {@link RegistryTrustDigest} of that snapshot. Both are REGISTRY-WIDE, so a
 * change to any model's generation setting or accepted-response-id policy - including a fallback the route can only reach through the ladder - changes every
 * route's identity. The {@code v3} namespace is always present, so entries written before this repair (no suffix, or
 * campaign 73's member-only {@code #gen:} suffix, or {@code gen/v2:} before trust-policy partitioning) are unreachable from both tiers.
 *
 * <p>{@link #members()} and {@link #publishable(String)} keep campaign 73's second guard: an answer is published, or a
 * shared result accepted, only when the model that served it is one of the route's members, or when no member and not
 * the serving model declares a setting (the pre-control behaviour for setting-free deployments).
 */
public record GenerationScope(String identity, Set<String> members, RegistrySnapshot pinned, boolean membersDeclare) {

    public static final String NAMESPACE = "gen/v3:";

    /** No registry: nothing can declare a setting; every answer publishes, in its own namespace. */
    public static final GenerationScope NONE = new GenerationScope(NAMESPACE + "no-registry", Set.of(), null, false);

    public GenerationScope {
        identity = identity == null ? NAMESPACE + "no-registry" : identity;
        members = members == null ? Set.of() : Set.copyOf(members);
    }

    /** The scope of {@code memberNames} (candidate names or ids) on {@code pinned}. */
    public static GenerationScope of(RegistrySnapshot pinned, Collection<String> memberNames) {
        if (pinned == null) {
            return NONE;
        }
        Set<String> names = new TreeSet<>();
        boolean declared = false;
        for (String name : memberNames) {
            if (name == null) {
                continue;
            }
            names.add(name);
            RegistrySnapshot.ModelEntry entry = pinned.entry(name);
            names.add(entry == null ? name : entry.modelId());
            declared |= GenerationControls.reasoningEffort(entry) != null;
        }
        return new GenerationScope(NAMESPACE + RegistryGenerationDigest.of(pinned) + ":trust:" + RegistryTrustDigest.of(pinned), names, pinned, declared);
    }

    /** Whether an answer served by {@code servedModel} may be published under, or shared into, this scope. */
    public boolean publishable(String servedModel) {
        if (pinned == null) {
            return true;
        }
        if (servedModel == null) {
            return !membersDeclare;
        }
        if (members.contains(servedModel)) {
            return true;
        }
        RegistrySnapshot.ModelEntry entry = pinned.entry(servedModel);
        if (entry != null && members.contains(entry.modelId())) {
            return true;
        }
        return !membersDeclare && GenerationControls.reasoningEffort(entry) == null;
    }
}
