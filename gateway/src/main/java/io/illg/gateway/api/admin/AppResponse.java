package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.identity.AccountStatus;
import io.illg.gateway.identity.App;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Workspace (app) view returned by the admin API — mirrors {@link OrganizationResponse}. */
public record AppResponse(
        UUID id,
        @JsonProperty("org_id") UUID orgId,
        String name,
        @JsonProperty("max_budget") BigDecimal maxBudget,
        AccountStatus status,
        @JsonProperty("created_at") Instant createdAt,
        // Slice 1a — batched keys-count (null outside the list; users_count is 1b).
        @JsonProperty("keys_count") Long keysCount
) {
    /** Single-entity view (create/get) — no list count. */
    public static AppResponse from(App app) {
        return from(app, null);
    }

    /** List-row view — carries the batched keys count. */
    public static AppResponse from(App app, Long keysCount) {
        return new AppResponse(app.getId(), app.getOrgId(), app.getName(), app.getMaxBudget(),
                app.getStatus(), app.getCreatedAt(), keysCount);
    }
}
