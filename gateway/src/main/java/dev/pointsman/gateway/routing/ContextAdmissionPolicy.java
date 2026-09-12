package dev.pointsman.gateway.routing;

/**
 * What the gateway requires of the context arithmetic before it admits a request
 * ({@code pointsman.context.admission-policy}, September 2026 review).
 *
 * <p>An enum rather than a boolean for the reason given on {@code BudgetFailureMode}: the same
 * choice is spelled with three different polarities across the gateways that ship it, and a
 * boolean would be a coin flip for the next reader.
 *
 * <p>This is deliberately NOT the same knob as what to do when the count itself is unusable. A
 * request whose size cannot be established is a different condition from one whose size is known
 * and does not fit, and folding them together would hide which one happened.
 */
public enum ContextAdmissionPolicy {

    /**
     * Admit what the selected model's provider would accept. Input alone must fit the model's
     * input ceiling. Input plus the reserved output must fit the shared window UNLESS the row
     * declares that the provider truncates at the boundary instead of refusing, in which case the
     * over-ask is the provider's documented behaviour and refusing it here would be the gateway
     * inventing a limit its provider does not have. The default: a gateway that refuses what its
     * provider would have served is lying about capability.
     */
    PROVIDER_COMPATIBLE,

    /**
     * Require room for the whole requested output, whatever the provider would tolerate. Input
     * plus reserved output must fit the shared window even on a model that would truncate. For
     * callers who would rather be refused up front than receive a reply that stops mid-sentence.
     * Deliberately stricter, and it never silently shrinks a caller's requested cap to make room.
     */
    RESERVE_OUTPUT
}
