package dev.pointsman.gateway.identity;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * The denormalized identity + thresholds for one API key, resolved once and cached (L1 Caffeine + L2
 * Redis). A single lookup gives the rate limiter everything it needs to enforce all layers — no joins
 * or extra reads on the hot path.
 *
 * <h2>D3 — authoritative-on-key</h2>
 * The per-level limits below are fetched from the ids <b>stored on the key</b> ({@code orgId}/{@code
 * appId}/{@code userId}) at cache-load time (see {@link IdentityResolver#buildBundle}). The resolver
 * never re-derives the parent chain from the user row; {@code IdentityAdminService} guarantees chain
 * consistency at write time. So a key with only {@code app_id}/{@code org_id} (no user) resolves through
 * the identical path as a key with a user — {@code userLimits} is just {@link Limits#NONE}.
 *
 * <h2>{@code active}</h2>
 * True only if the key itself is usable (ACTIVE, not expired) <b>and every present parent is ACTIVE</b>.
 * A suspended — or referenced-but-missing — org/app/user makes the whole identity inactive, so the
 * gateway fails closed: suspending a parent immediately stops all of its keys.
 *
 * <h2>The scope chain (S2)</h2>
 * The four {@link AllowPolicy} fields are the levels of {@code A_eff = org ∩ app ∩ user ∩ key}
 * (INHERIT = identity; an absent parent IS Inherit — the twin of {@code Limits.NONE}). The bundle
 * stores <b>identifiers and policy only</b> (REQ-S2-11): model metadata — capability, lifecycle,
 * pricing — lives in the registry and joins at request time via the pinned snapshot inside
 * {@code EffectiveAllowSetCalculator}, which is why registry writes never invalidate bundles.
 * The old {@code allowsModel()} is deleted: membership questions go through A\*, computed by the
 * one calculator — never a string check on a raw list.
 *
 * <p>{@code defaultModel} is the most-specific default in the chain (key-level only in v1).
 * The three nullable policy overrides ride the bundle so the resolver can build the effective
 * {@code ResolutionPolicy} without a second lookup; null = the global default applies.
 */
public record IdentityBundle(
        UUID keyId,
        boolean active,
        UUID orgId,
        UUID appId,
        UUID userId,
        Limits keyLimits,
        Limits userLimits,
        Limits appLimits,
        Limits orgLimits,
        AllowPolicy orgAllow,
        AllowPolicy appAllow,
        AllowPolicy userAllow,
        AllowPolicy keyAllow,
        String defaultModel,
        String resolutionUnknownModel,
        String resolutionOnDenied,
        Boolean successorInheritsAllowlist,
        String fallbackMode,
        String routePreference,
        /** Non-null iff the key is the OLD half of a rotation: when its overlap window ends.
         *  Rides the bundle so the filter can warn the still-deployed client (V36). */
        java.time.Instant rotationExpiresAt,
        /** The credential's scope (V26; Arc D): the stored anchor the flip loads the REAL path
         *  from. Null on pre-flip L2-serialized bundles and anonymous identities - a null here
         *  always degrades to the app/org derivation, never to an error. */
        UUID scopeId,
        /** The credential's RESOLVED path (Arc D2): loaded once at bundle build, so the flip
         *  costs zero queries per request. Null on older L2 entries, anonymous identities,
         *  and unprojected scopes - each degrades to the derivation, counted. SAFETY RESTS ON
         *  ANCESTRY BEING IMMUTABLE: nothing in the codebase can re-parent a scope today
         *  (no setter, no SQL), so a cached path cannot go stale within its TTL. THE SLICE
         *  THAT IMPLEMENTS RE-PARENTING INHERITS A HARD PRECONDITION: invalidate or version
         *  every cached bundle whose path contains a moved scope - this javadoc is the filed
         *  obligation. */
        dev.pointsman.gateway.core.scope.ScopePath resolvedPath,
        /** The key's own {@code expires_at} (September 2026 review, G09): the one deadline the
         *  passage of time crosses. {@code active} is the load-time verdict on status and the
         *  parents' status - facts that change only through admin writes, which pub/sub
         *  invalidation propagates instantly - while THIS instant is compared against the clock
         *  on every authentication ({@link #usableAt}), so a bundle warmed just before expiry
         *  cannot outlive it by a cache TTL. Null means the key never expires. Null also on a
         *  pre-G09 serialized bundle, which the L2 prefix bump makes unreadable rather than
         *  silently immortal. */
        java.time.Instant expiresAt,
        /** V65: the key's override of pointsman.resolution.omitted-model (route | refuse); null = the global setting.
         *  Null also on a bundle serialized before the field existed, which reads as "the global setting". */
        String resolutionOmittedModel) {

    /** The pre-V65 canonical shape: no per-key omitted-model override. */
    public IdentityBundle(UUID keyId, boolean active, UUID orgId, UUID appId, UUID userId,
                          Limits keyLimits, Limits userLimits, Limits appLimits, Limits orgLimits,
                          AllowPolicy orgAllow, AllowPolicy appAllow, AllowPolicy userAllow,
                          AllowPolicy keyAllow, String defaultModel, String resolutionUnknownModel,
                          String resolutionOnDenied, Boolean successorInheritsAllowlist,
                          String fallbackMode, String routePreference,
                          java.time.Instant rotationExpiresAt, UUID scopeId,
                          dev.pointsman.gateway.core.scope.ScopePath resolvedPath, java.time.Instant expiresAt) {
        this(keyId, active, orgId, appId, userId, keyLimits, userLimits, appLimits, orgLimits,
                orgAllow, appAllow, userAllow, keyAllow, defaultModel, resolutionUnknownModel,
                resolutionOnDenied, successorInheritsAllowlist, fallbackMode, routePreference,
                rotationExpiresAt, scopeId, resolvedPath, expiresAt, null);
    }

    /** The pre-G09 canonical shape: every existing caller, and the L2 JSON of that era. */
    public IdentityBundle(UUID keyId, boolean active, UUID orgId, UUID appId, UUID userId,
                          Limits keyLimits, Limits userLimits, Limits appLimits, Limits orgLimits,
                          AllowPolicy orgAllow, AllowPolicy appAllow, AllowPolicy userAllow,
                          AllowPolicy keyAllow, String defaultModel, String resolutionUnknownModel,
                          String resolutionOnDenied, Boolean successorInheritsAllowlist,
                          String fallbackMode, String routePreference,
                          java.time.Instant rotationExpiresAt, UUID scopeId,
                          dev.pointsman.gateway.core.scope.ScopePath resolvedPath) {
        this(keyId, active, orgId, appId, userId, keyLimits, userLimits, appLimits, orgLimits,
                orgAllow, appAllow, userAllow, keyAllow, defaultModel, resolutionUnknownModel,
                resolutionOnDenied, successorInheritsAllowlist, fallbackMode, routePreference,
                rotationExpiresAt, scopeId, resolvedPath, null);
    }

    /**
     * Whether this identity may authenticate NOW: the load-time verdict on status and parents,
     * AND the key's own expiry judged against the caller's clock. Until G09 the filter read the
     * frozen boolean alone, so a key whose expires_at passed while its bundle was warm kept
     * authenticating until the cache entry aged out (up to about 84 seconds with Redis).
     */
    public boolean usableAt(java.time.Instant now) {
        return active && (expiresAt == null || expiresAt.isAfter(now));
    }

    public IdentityBundle {
        // Defensive: a level is never null — absent means Inherit (keeps L2-deserialized and
        // hand-built bundles honest without null checks at every consumer).
        orgAllow = orgAllow == null ? AllowPolicy.inherit() : orgAllow;
        appAllow = appAllow == null ? AllowPolicy.inherit() : appAllow;
        userAllow = userAllow == null ? AllowPolicy.inherit() : userAllow;
        keyAllow = keyAllow == null ? AllowPolicy.inherit() : keyAllow;
    }

    /** Pre-V12 shape (existing producers/tests): no per-key fallback directives. */
    public IdentityBundle(UUID keyId, boolean active, UUID orgId, UUID appId, UUID userId,
                          Limits keyLimits, Limits userLimits, Limits appLimits, Limits orgLimits,
                          AllowPolicy orgAllow, AllowPolicy appAllow, AllowPolicy userAllow,
                          AllowPolicy keyAllow, String defaultModel, String resolutionUnknownModel,
                          String resolutionOnDenied, Boolean successorInheritsAllowlist) {
        this(keyId, active, orgId, appId, userId, keyLimits, userLimits, appLimits, orgLimits,
                orgAllow, appAllow, userAllow, keyAllow, defaultModel,
                resolutionUnknownModel, resolutionOnDenied, successorInheritsAllowlist,
                null, null, null, null);
    }

    /** Pre-V36 shape (existing producers/tests): not the old half of any rotation. */
    public IdentityBundle(UUID keyId, boolean active, UUID orgId, UUID appId, UUID userId,
                          Limits keyLimits, Limits userLimits, Limits appLimits, Limits orgLimits,
                          AllowPolicy orgAllow, AllowPolicy appAllow, AllowPolicy userAllow,
                          AllowPolicy keyAllow, String defaultModel, String resolutionUnknownModel,
                          String resolutionOnDenied, Boolean successorInheritsAllowlist,
                          String fallbackMode, String routePreference) {
        this(keyId, active, orgId, appId, userId, keyLimits, userLimits, appLimits, orgLimits,
                orgAllow, appAllow, userAllow, keyAllow, defaultModel,
                resolutionUnknownModel, resolutionOnDenied, successorInheritsAllowlist,
                fallbackMode, routePreference, null, null);
    }

    /** Pre-Arc-D shape (existing producers/tests): no credential scope on the bundle. */
    public IdentityBundle(UUID keyId, boolean active, UUID orgId, UUID appId, UUID userId,
                          Limits keyLimits, Limits userLimits, Limits appLimits, Limits orgLimits,
                          AllowPolicy orgAllow, AllowPolicy appAllow, AllowPolicy userAllow,
                          AllowPolicy keyAllow, String defaultModel, String resolutionUnknownModel,
                          String resolutionOnDenied, Boolean successorInheritsAllowlist,
                          String fallbackMode, String routePreference,
                          java.time.Instant rotationExpiresAt) {
        this(keyId, active, orgId, appId, userId, keyLimits, userLimits, appLimits, orgLimits,
                orgAllow, appAllow, userAllow, keyAllow, defaultModel,
                resolutionUnknownModel, resolutionOnDenied, successorInheritsAllowlist,
                fallbackMode, routePreference, rotationExpiresAt, null, null);
    }

    /** Pre-Arc-D2 shape: a credential scope but no resolved path riding the bundle. */
    public IdentityBundle(UUID keyId, boolean active, UUID orgId, UUID appId, UUID userId,
                          Limits keyLimits, Limits userLimits, Limits appLimits, Limits orgLimits,
                          AllowPolicy orgAllow, AllowPolicy appAllow, AllowPolicy userAllow,
                          AllowPolicy keyAllow, String defaultModel, String resolutionUnknownModel,
                          String resolutionOnDenied, Boolean successorInheritsAllowlist,
                          String fallbackMode, String routePreference,
                          java.time.Instant rotationExpiresAt, UUID scopeId) {
        this(keyId, active, orgId, appId, userId, keyLimits, userLimits, appLimits, orgLimits,
                orgAllow, appAllow, userAllow, keyAllow, defaultModel,
                resolutionUnknownModel, resolutionOnDenied, successorInheritsAllowlist,
                fallbackMode, routePreference, rotationExpiresAt, scopeId, null);
    }

    /** Per-level limits; any field {@code null} = no limit at that level. (The per-level budget window
     *  was dropped in the V21 cleanup — it was resolved but never read; every budget counter buckets on
     *  the ONE engine-global window.) */
    /** SLIMMED TO CONCURRENCY ALONE since the columns retired: rpm/tpm/budget live as RULES in
     *  limit_rules, resolved by the engine - concurrency is the one column-backed limit left,
     *  a gauge of the present with no rule form by ruling. */
    public record Limits(Integer concurrency) {
        /** A level that contributes no limits (an absent parent, or a key with no overrides). */
        public static final Limits NONE = new Limits((Integer) null);
    }

    /** An all-INHERIT chain with the given limits — the anonymous identity's shape (REQ-S3-12)
     *  and the standalone-key baseline: "no key" never means "no filter". */
    public static IdentityBundle allInherit(UUID keyId, boolean active, Limits keyLimits) {
        return new IdentityBundle(keyId, active, null, null, null, keyLimits,
                Limits.NONE, Limits.NONE, Limits.NONE,
                AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(),
                AllowPolicy.inherit(), null, null, null, null);
    }
}
