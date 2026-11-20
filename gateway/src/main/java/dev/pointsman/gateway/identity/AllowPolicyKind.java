package dev.pointsman.gateway.identity;

/**
 * The stored discriminator of a scope level's allow policy — the {@code allow_policy} column on
 * {@code organizations}/{@code apps}/{@code users}/{@code api_keys} (V11, CHECK-constrained to
 * these two values). One canonical sentinel at every level (REQ-S2-08): there is no
 * context-dependent special like "all-proxy-models" vs "all-team-models" — the LiteLLM
 * #17283/#18251 class where the sentinels drifted apart and an empty team list bypassed the org.
 *
 * <p>The DOMAIN type the bundle carries is the sealed {@link AllowPolicy}; this enum is only the
 * persistence shape ({@code EXPLICIT} pairs with a non-empty {@code allowed_models} array —
 * enforced at the admin API, REQ-S2-04).
 */
public enum AllowPolicyKind {
    /** This level restricts to exactly its {@code allowed_models} set (never empty). */
    EXPLICIT,
    /** This level contributes no restriction — the intersection identity (root INHERIT = all). */
    INHERIT
}
