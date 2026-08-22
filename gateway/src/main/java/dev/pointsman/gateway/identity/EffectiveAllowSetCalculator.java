package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.identity.EffectiveAllowSet.AllowedModel;
import dev.pointsman.gateway.identity.EffectiveAllowSet.Provenance;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * THE A\* computation (REQ-S2-08: exactly one function, every consumer uses it — the pipeline,
 * {@code GET /v1/models}, the admin shadowed-grant check; there is no second implementation to
 * drift, the LiteLLM #26420 class).
 *
 * <pre>
 * A_eff = A_org ∩ A_app ∩ A_user ∩ A_key      (INHERIT = identity: no restriction contributed)
 * A*    = lifecycleFilter( successorExpand( A_eff ) )
 * </pre>
 *
 * <p><b>Intersection first</b> — a lower level can only narrow, never widen (the IAM/SCP model;
 * REQ-S2-02): a key-level grant absent from the user's explicit set is NOT in A_eff. Successor
 * expansion applies AFTER intersection: the retired name had to be granted at every restricting
 * level, and its successor stands in exactly there — one hop, admin-authored edges only, gated by
 * {@code pointsman.lifecycle.successor-inherits-allowlist} (scope-chain precedence: key override →
 * global; the key override rides the bundle).
 *
 * <p><b>Purity (REQ-S2-07):</b> a pure function of (scope chain, policy, snapshot) — no I/O, no
 * clock, no randomness; the {@code retirement_date} is state to READ, never evaluated against
 * now(). <b>Snapshot pinning (REQ-S2-01)</b> is the caller's job: pass the request's pinned
 * snapshot; this class never fetches one.
 *
 * <p><b>Dangling names (REQ-S2-11):</b> an allow-list entry with no registry record contributes
 * nothing — it cannot be routed, priced, or capability-checked, so exclusion is the only
 * fail-safe move (the admin write warned about it; the hygiene report lists it).
 */
@Component
public class EffectiveAllowSetCalculator {

    private final boolean successorInheritsDefault;

    /** The configured global default, for callers that resolve the per-key override themselves. */
    public boolean successorInheritsDefault() {
        return successorInheritsDefault;
    }

    public EffectiveAllowSetCalculator(
            @Value("${pointsman.lifecycle.successor-inherits-allowlist:true}") boolean successorInheritsDefault) {
        this.successorInheritsDefault = successorInheritsDefault;
    }

    /** A\* under the effective inheritance flag (the key's override when present, else global). */
    public EffectiveAllowSet compute(IdentityBundle bundle, RegistrySnapshot snapshot) {
        boolean inherits = bundle.successorInheritsAllowlist() != null
                ? bundle.successorInheritsAllowlist()
                : successorInheritsDefault;
        return compute(bundle, snapshot, inherits);
    }

    /**
     * The raw four-level intersection ALONE - no successor expansion, no lifecycle filter, no
     * snapshot. {@code null} means unrestricted (every level INHERIT). Exposed for the Arc D
     * shadow, which compares this against the tree-side composition: the comparable object is
     * the intersection BEFORE the registry post-processing, because the tree side composes
     * stored sets and the post-processing applies identically downstream of both. One
     * implementation, two exposure points - {@link #compute} calls this, never a twin.
     */
    public static Set<String> rawIntersection(IdentityBundle bundle) {
        Set<String> aEff = null;   // null = unrestricted so far (all levels INHERIT)
        for (AllowPolicy level : List.of(bundle.orgAllow(), bundle.appAllow(),
                bundle.userAllow(), bundle.keyAllow())) {
            if (level instanceof AllowPolicy.Explicit(Set<String> models)) {
                if (aEff == null) {
                    aEff = new HashSet<>(models);
                } else {
                    aEff.retainAll(models);
                }
            }
        }
        return aEff;
    }

    /** The pure core — exposed for property tests (REQ-S2-07) and the admin preview. */
    public EffectiveAllowSet compute(IdentityBundle bundle, RegistrySnapshot snapshot,
                                     boolean successorInherits) {
        // ── composition: intersection over EXPLICIT levels; INHERIT drops out ──
        Set<String> aEff = rawIntersection(bundle);
        Set<String> restricting = new LinkedHashSet<>();
        List<Map.Entry<String, AllowPolicy>> chain = List.of(
                Map.entry("org", bundle.orgAllow()),
                Map.entry("app", bundle.appAllow()),
                Map.entry("user", bundle.userAllow()),
                Map.entry("key", bundle.keyAllow()));
        for (Map.Entry<String, AllowPolicy> level : chain) {
            if (level.getValue() instanceof AllowPolicy.Explicit(Set<String> models)) {
                restricting.add(level.getKey());
            }
        }
        return postProcess(aEff, restricting, snapshot, successorInherits);
    }

    /**
     * The registry post-processing over an already-composed raw set (Arc D): the flip's
     * tree-side decider composes the stored rows and hands the result here, so successor
     * expansion and the lifecycle filter apply IDENTICALLY whichever side composed. One
     * implementation, exposed twice - the same discipline as {@link #rawIntersection}.
     * {@code raw == null} means unrestricted.
     */
    public EffectiveAllowSet computeFromRaw(Set<String> raw, Set<String> restrictingLabels,
                                            RegistrySnapshot snapshot, boolean successorInherits) {
        return postProcess(raw, new LinkedHashSet<>(restrictingLabels), snapshot, successorInherits);
    }

    private static EffectiveAllowSet postProcess(Set<String> aEff, Set<String> restricting,
                                                 RegistrySnapshot snapshot, boolean successorInherits) {
        boolean unrestricted = aEff == null;
        boolean intersectionEmpty = !unrestricted && aEff.isEmpty();
        if (unrestricted) {
            // Root INHERIT = the full serviceable catalog (enabled rows only, by snapshot
            // construction) — "all models" as explicit semantics, never an empty-list sentinel.
            aEff = snapshot.models().keySet();
        }

        // ── successorExpand (one hop, after intersection) then lifecycleFilter ──
        Map<String, AllowedModel> members = new TreeMap<>();
        Map<String, String> droppedRetired = new TreeMap<>();
        for (String name : aEff) {
            RegistrySnapshot.ModelEntry entry = snapshot.models().get(name);
            if (entry == null) {
                continue;   // dangling name — inert at runtime (REQ-S2-11)
            }
            if (entry.lifecycle() == Lifecycle.RETIRED) {
                String successor = entry.successorModel();
                if (successorInherits && successor != null) {
                    RegistrySnapshot.ModelEntry successorEntry = snapshot.models().get(successor);
                    // ONE hop, and the hop must land on a live record: a retired-or-missing
                    // successor never chains (REQ-REG-04 prevents authoring these; this is the
                    // read-side backstop).
                    if (successorEntry != null && successorEntry.lifecycle() != Lifecycle.RETIRED) {
                        merge(members, successor, new Provenance.InheritedFrom(name),
                                successorEntry.lifecycle());
                        continue;
                    }
                }
                droppedRetired.put(name, successor == null ? "" : successor);
                continue;
            }
            // lifecycleFilter keeps ACTIVE/LEGACY/DEPRECATED (DEPRECATED flagged via its
            // lifecycle for stage-7 deprioritization — a later slice reads it).
            merge(members, name, Provenance.Direct.INSTANCE, entry.lifecycle());
        }
        return new EffectiveAllowSet(members, restricting, droppedRetired, intersectionEmpty);
    }

    /** Duplicate collapse (REQ-S2-05): same target from several origins merges, keeping each. */
    private static void merge(Map<String, AllowedModel> members, String modelId,
                              Provenance provenance, Lifecycle lifecycle) {
        members.merge(modelId, new AllowedModel(modelId, Set.of(provenance), lifecycle),
                (existing, incoming) -> {
                    Set<Provenance> merged = new HashSet<>(existing.provenances());
                    merged.addAll(incoming.provenances());
                    return new AllowedModel(modelId, merged, lifecycle);
                });
    }
}
