package io.illg.gateway.identity;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Test-only bridge from the PRE-SPINE bundle signature to the reshaped {@link IdentityBundle}:
 * the old trailing {@code List<String> allowedModels} maps to the key level's policy exactly as
 * the V11 backfill ruled (D-S2-2 — non-empty ⇒ EXPLICIT, null/empty ⇒ INHERIT), parents INHERIT.
 * One reviewed mapping instead of eighteen hand-edited fixtures; new tests author the real
 * scope-chain shape directly.
 */
public final class TestBundles {

    private TestBundles() { }

    public static IdentityBundle bundle(UUID keyId, boolean active, UUID orgId, UUID appId, UUID userId,
                                        IdentityBundle.Limits keyLimits, IdentityBundle.Limits userLimits,
                                        IdentityBundle.Limits appLimits, IdentityBundle.Limits orgLimits,
                                        Map<String, ModelLimit> modelLimits, List<String> allowedModels) {
        AllowPolicy keyAllow = allowedModels == null || allowedModels.isEmpty()
                ? AllowPolicy.inherit()
                : new AllowPolicy.Explicit(Set.copyOf(allowedModels));
        return new IdentityBundle(keyId, active, orgId, appId, userId,
                keyLimits, userLimits, appLimits, orgLimits, modelLimits,
                AllowPolicy.inherit(), AllowPolicy.inherit(), AllowPolicy.inherit(), keyAllow,
                null, null, null, null);
    }
}
