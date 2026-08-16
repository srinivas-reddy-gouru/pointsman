package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.registry.RegistrySnapshot;

/**
 * The request's pinned pipeline state, threaded from the controller into routing: the ONE
 * snapshot every decision uses (REQ-S2-01 — a mid-request registry flip is invisible), the
 * computed A\*, the extracted requires(r), and the resolution outcome. {@code CapabilityFilter}
 * narrows every (re-)derived candidate set to E(r) with it; Gate 2 asserts against it immediately
 * pre-dispatch.
 *
 * <p>Null in legacy/unit callers (router mechanics tests): the E(r) filter and Gate 2 then skip —
 * enforcement is a property of the HTTP pipeline, where the controller ALWAYS supplies the
 * context (the adversarial T-4 tests run through HTTP precisely so the enforcement stack is in
 * the tested path).
 */
public record PipelineContext(
        RegistrySnapshot snapshot,
        EffectiveAllowSet allowSet,
        Requirements requirements,
        ResolutionOutcome outcome) {

    /** Whether {@code modelId} is dispatchable under this context — THE Gate-2 predicate
     *  (∈ A\* ∧ lifecycle ≠ RETIRED ∧ satisfies(requires)), also used by the E(r) filter so both
     *  layers share one implementation (REQ-REG-02's one-check rule). */
    public boolean eligible(String modelId) {
        return violation(modelId) == null;
    }

    /** The Gate-2 verdict with its reason: null = dispatchable; otherwise which leg failed
     *  (feeds the invariant-breach message — a fired gate must say WHY, inv. 8). */
    public String violation(String modelId) {
        EffectiveAllowSet.AllowedModel member = allowSet.member(modelId);
        if (member == null) {
            return "is outside the effective allowed set A*";
        }
        if (member.lifecycle() == dev.pointsman.gateway.registry.Lifecycle.RETIRED) {
            return "is RETIRED";
        }
        RegistrySnapshot.ModelEntry entry = snapshot.models().get(modelId);
        if (entry == null) {
            return "has no registry record in the pinned snapshot";
        }
        if (!entry.capabilityVector().satisfies(requirements)) {
            return "does not satisfy requires(r): missing "
                    + entry.capabilityVector().missing(requirements);
        }
        return null;
    }
}
