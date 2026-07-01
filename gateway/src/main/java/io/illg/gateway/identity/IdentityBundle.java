package io.illg.gateway.identity;

import io.illg.gateway.tenancy.BudgetReset;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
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
        Map<String, ModelLimit> modelLimits,
        List<String> allowedModels) {

    /** Per-level limits; any field {@code null} = no limit at that level. */
    public record Limits(Integer rpm, Integer tpm, BigDecimal budget, Integer concurrency,
                         BudgetReset budgetWindow) {
        /** A level that contributes no limits (an absent parent, or a key with no overrides). */
        public static final Limits NONE = new Limits(null, null, null, null, null);
    }

    /** Whether {@code model} is permitted by this key's allow-list ({@code null}/empty = all models). */
    public boolean allowsModel(String model) {
        return allowedModels == null || allowedModels.isEmpty() || allowedModels.contains(model);
    }
}
