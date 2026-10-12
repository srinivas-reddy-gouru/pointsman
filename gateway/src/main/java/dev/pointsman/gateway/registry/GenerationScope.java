package dev.pointsman.gateway.registry;

import java.util.Collection;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The generation configuration a request's cached answer is identified by (campaign 73, Review 72 F1). Computed ONCE
 * per request from the snapshot the request was ADMITTED under (never re-read from the live registry), over every
 * model the route can be served by: the model itself for a direct route, every configured candidate for a group or a
 * tier. Lookup, single-flight and publication all use this one value, so an answer generated under one configuration
 * can never be published, shared or found under another.
 *
 * <p>{@link #identity()} is EMPTY when no member declares a generation setting: every key that existed before the
 * control is byte-identical. Otherwise it lists each member's setting, so changing any member's effort changes the
 * group's key.
 *
 * <p>{@link #publishable(String)} is the publication rule: the attempt that actually served must belong to the scope.
 * A member was dispatched with its pinned setting (the adapter refuses an attempt whose live row disagrees with the
 * pin), so its answer matches the identity. A model outside the scope (a fallback beyond the group) is publishable only
 * when nothing in the scope or the served row declares a setting, which is exactly the behaviour before the control.
 */
public record GenerationScope(String identity, Set<String> members, RegistrySnapshot pinned) {

    /** No configuration known (no registry): the identity is empty and every answer publishes, as before. */
    public static final GenerationScope NONE = new GenerationScope("", Set.of(), null);

    public GenerationScope {
        identity = identity == null ? "" : identity;
        members = members == null ? Set.of() : Set.copyOf(members);
    }

    /** The scope of {@code memberNames} (candidate names or ids) on {@code pinned}. */
    public static GenerationScope of(RegistrySnapshot pinned, Collection<String> memberNames) {
        if (pinned == null) {
            return NONE;
        }
        Set<String> names = new TreeSet<>();
        TreeMap<String, String> settings = new TreeMap<>();
        boolean declared = false;
        for (String name : memberNames) {
            if (name == null) {
                continue;
            }
            names.add(name);
            RegistrySnapshot.ModelEntry entry = pinned.entry(name);
            String id = entry == null ? name : entry.modelId();
            names.add(id);
            String effort = GenerationControls.reasoningEffort(entry);
            declared |= effort != null;
            settings.put(id, effort == null ? "-" : effort);
        }
        if (!declared) {
            return new GenerationScope("", names, pinned);
        }
        StringBuilder b = new StringBuilder("gen/v1:");
        settings.forEach((m, e) -> b.append(m).append('=').append(e).append(','));
        return new GenerationScope(b.toString(), names, pinned);
    }

    /** Whether an answer served by {@code servedModel} may be published under this scope (see the class note). */
    public boolean publishable(String servedModel) {
        if (pinned == null) {
            return identity.isEmpty();
        }
        if (servedModel == null) {
            return identity.isEmpty();
        }
        if (members.contains(servedModel)) {
            return true;
        }
        RegistrySnapshot.ModelEntry entry = pinned.entry(servedModel);
        if (entry != null && members.contains(entry.modelId())) {
            return true;
        }
        return identity.isEmpty() && GenerationControls.reasoningEffort(entry) == null;
    }
}
