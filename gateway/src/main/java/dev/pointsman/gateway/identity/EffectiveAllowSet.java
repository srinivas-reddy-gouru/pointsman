package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.registry.Lifecycle;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A\* — the effective allowed set for one request: immutable, request-scoped, computed exactly
 * once by {@link EffectiveAllowSetCalculator} (REQ-S2-08's one-function rule; every consumer —
 * pipeline, {@code GET /v1/models}, admin previews — reads THIS type). Postconditions (S2
 * contract): no member is RETIRED; every member carries provenance and lifecycle; the allow-list
 * rows were not touched.
 *
 * <p>{@code intersectionEmpty} distinguishes the two exhaustion flavors of REQ-S2-06:
 * (b) disjoint levels emptied A_eff itself vs (a) A_eff was non-empty but lifecycle filtering
 * retired everything ({@link #droppedRetired} is the 403 body's retired→successor evidence).
 */
public record EffectiveAllowSet(
        Map<String, AllowedModel> members,
        Set<String> restrictingLevels,
        Map<String, String> droppedRetired,
        boolean intersectionEmpty) {

    /** Level names in chain order, for {@code restrictingLevels} and diagnostics. */
    public static final List<String> LEVELS = List.of("org", "app", "user", "key");

    public EffectiveAllowSet {
        members = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(members));
        restrictingLevels = java.util.Collections.unmodifiableSet(
                new java.util.LinkedHashSet<>(restrictingLevels));
        // TreeMap tolerates no null values; droppedRetired maps name → successor-or-"" (absent).
        droppedRetired = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(droppedRetired));
    }

    /** One member of A\*: the concrete model id, WHY it is present, and its lifecycle state.
     *  Provenances is a set — duplicate collapse (REQ-S2-05) keeps every origin. */
    public record AllowedModel(String modelId, Set<Provenance> provenances, Lifecycle lifecycle) {
        public AllowedModel {
            provenances = Set.copyOf(provenances);
        }

        /** Whether any origin is a retired-name inheritance (feeds X-Model-Resolution). */
        public boolean inherited() {
            return provenances.stream().anyMatch(p -> p instanceof Provenance.InheritedFrom);
        }
    }

    /** Why a member is in A\* (REQ-S2-03). */
    public sealed interface Provenance permits Provenance.Direct, Provenance.InheritedFrom {
        record Direct() implements Provenance {
            public static final Direct INSTANCE = new Direct();
        }

        /** Stood in for {@code retiredName} via its one-hop successor edge. */
        record InheritedFrom(String retiredName) implements Provenance { }
    }

    public boolean contains(String modelId) {
        return modelId != null && members.containsKey(modelId);
    }

    public AllowedModel member(String modelId) {
        return members.get(modelId);
    }

    public boolean isEmpty() {
        return members.isEmpty();
    }

    public int size() {
        return members.size();
    }

    /** Deterministically ordered member ids (TreeMap keys) — E(r) and error bodies read these. */
    public Collection<String> modelIds() {
        return members.keySet();
    }

    /** How many members are present via retired-name inheritance (span attribute). */
    public long inheritedCount() {
        return members.values().stream().filter(AllowedModel::inherited).count();
    }
}
