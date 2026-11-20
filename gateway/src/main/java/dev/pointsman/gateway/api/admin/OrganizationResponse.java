package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.AccountStatus;
import dev.pointsman.gateway.identity.Organization;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Organization view returned by the admin API. */
public record OrganizationResponse(
        UUID id,
        String name,
        @JsonProperty("max_budget") BigDecimal maxBudget,
        // P5a: the full limit truth (additive) — a partial view invites editing blind
        @JsonProperty("rpm_limit") Integer rpmLimit,
        @JsonProperty("tpm_limit") Integer tpmLimit,
        @JsonProperty("concurrency_limit") Integer concurrencyLimit,
        @JsonProperty("budget_window") dev.pointsman.gateway.tenancy.BudgetReset budgetWindow,
        // retention-a: the SET operational-data retention (null = gateway default, 365). decision_log is
        // additionally operator-capped — surfacing that effective value is retention-b's job.
        @JsonProperty("retention_days") Integer retentionDays,
        AccountStatus status,
        @JsonProperty("created_at") Instant createdAt,
        // Batched per-page child counts (null outside the roster listing). Display-only, never a
        // sort key. Slice 1b makes users_count live (was a dimmed placeholder in 1a).
        @JsonProperty("apps_count") Long appsCount,
        @JsonProperty("keys_count") Long keysCount,
        @JsonProperty("users_count") Long usersCount,
        // Slice 2b: server-resolved set/effective/ceiling per metric (null outside the roster listing).
        // The reserved column reads THIS — never a client-side min (M-EFFECTIVE-FROM-SERVER).
        @JsonProperty("effective_limits") dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
        // Slice 3c: the rollup's as-of-consistent spend triple (null = no rollup row this window). The bar's
        // denominator is THIS effective, never the clamp's current one (M-BAR-DENOMINATOR-IS-ROLLUP).
        @JsonProperty("rollup") dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup,
        // V65: the tenant default model for requests that name none (null = none; a key's own default wins)
        @JsonProperty("default_model") String defaultModel
) {
    /** Single-entity view (create/update/get) — no list counts, no effective, no rollup. */
    public static OrganizationResponse from(Organization org, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own) {
        return from(org, own, null, null, null, null, null);
    }

    /** Roster-row view (Slice 2b) — counts + effective limits; no rollup (pre-3c callers). */
    public static OrganizationResponse from(Organization org, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own,
                                            Long appsCount, Long keysCount, Long usersCount,
                                            dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return from(org, own, appsCount, keysCount, usersCount, effectiveLimits, null);
    }

    /** Roster-row view (Slice 3c) — counts + effective limits + the rollup spend triple. */
    public static OrganizationResponse from(Organization org, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own,
                                            Long appsCount, Long keysCount, Long usersCount,
                                            dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
                                            dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup) {
        // same JSON shape as always - the limit values now read from the org's RULES
        return new OrganizationResponse(org.getId(), org.getName(), own.budget(),
                own.rpm(), own.tpm(), org.getConcurrencyLimit(),
                own.window(), org.getRetentionDays(), org.getStatus(), org.getCreatedAt(),
                appsCount, keysCount, usersCount, effectiveLimits, rollup, org.getDefaultModel());
    }
}
