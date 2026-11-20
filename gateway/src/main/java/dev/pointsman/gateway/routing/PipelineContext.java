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
        ResolutionOutcome outcome,
        /** The context rule this request is admitted under, so every fallback hop is judged the
         *  same way the initial candidate set was (September 2026 review). */
        ContextAdmissionPolicy admissionPolicy,
        /** The output reservation to assume when the caller sent no cap - the same number the
         *  budget reserves, so the two cannot drift. */
        long assumedOutputTokens,
        dev.pointsman.gateway.identity.IdentityBundle identity) {

    public PipelineContext(RegistrySnapshot snapshot, EffectiveAllowSet allowSet, Requirements requirements,
                           ResolutionOutcome outcome, ContextAdmissionPolicy admissionPolicy, long assumedOutputTokens) {
        this(snapshot, allowSet, requirements, outcome, admissionPolicy, assumedOutputTokens, null);
    }

    /** Pre-review shape (unit fixtures and the explain service): the shipped policy and default. */
    public PipelineContext(RegistrySnapshot snapshot, EffectiveAllowSet allowSet,
                           Requirements requirements, ResolutionOutcome outcome) {
        this(snapshot, allowSet, requirements, outcome,
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE, 4096);
    }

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
        // THE SAME context rule the initial filter applied. Without this the fallback ladder -
        // which reaches dispatch through this predicate and never through the filter chain -
        // could hop onto a smaller model carrying a request the filter had already sized against
        // a larger one, and the provider refused what the gateway had admitted.
        String contextGap = contextViolation(entry);
        if (contextGap != null) {
            return contextGap;
        }
        // Exact-tokenizer mode: the floor above, and the reservation, were counted with these tables only. A candidate
        // declaring another (or none) would be judged and charged on a count never made with its own - so it is not a
        // destination, on the initial set, any fallback rung, a cascade escalation and at Gate 2 alike. Estimate mode
        // counts with no model's table (an empty set) and is untouched.
        if (!requirements.countedEncodings().isEmpty()) {
            String encoding = dev.pointsman.gateway.ratelimit.TokenEstimator.declaredEncoding(entry);
            if (encoding == null || !requirements.countedEncodings().contains(encoding)) {
                return "was not counted with its token encoding (tokenizer mode counted with "
                        + requirements.countedEncodings() + ")";
            }
        }
        return null;
    }

    /** True when {@code modelId} fails Gate 2 on the context leg ALONE: every other leg passes. The E(r) filter
     *  uses it to answer an emptied set with the documented context refusal rather than a capability one. */
    public boolean failsOnlyOnContext(String modelId) {
        String verdict = violation(modelId);
        RegistrySnapshot.ModelEntry entry = snapshot.models().get(modelId);
        return verdict != null && entry != null && verdict.equals(contextViolation(entry));
    }

    private String contextViolation(RegistrySnapshot.ModelEntry entry) {
        return ContextFit.violation(requirements.contextFloor(),
                requirements.outputFloor(), assumedOutputTokens, entry.contextWindow(),
                entry.maxInput(), entry.contextOverflow(), admissionPolicy);
    }
}
