package io.illg.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Spring Data repository for the append-only {@link UsageEvent} stream, plus the spend aggregates
 * that drive budget enforcement.
 */
public interface UsageEventRepository extends JpaRepository<UsageEvent, Long> {

    /** Total USD spent by one virtual key since {@code since} (0 when there are no events). */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.virtualKeyId = :keyId and u.createdAt >= :since")
    BigDecimal sumCostByVirtualKeyIdSince(@Param("keyId") UUID keyId, @Param("since") Instant since);

    /** Total USD spent by all of a tenant's keys since {@code since} (0 when there are no events). */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.tenantId = :tenantId and u.createdAt >= :since")
    BigDecimal sumCostByTenantIdSince(@Param("tenantId") UUID tenantId, @Param("since") Instant since);

    /** Total USD spent on one model since {@code since}, across all callers (per-model budgets). */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.model = :model and u.createdAt >= :since")
    BigDecimal sumCostByModelSince(@Param("model") String model, @Param("since") Instant since);

    /** Total USD spent across the whole gateway since {@code since} (the instance budget). */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u where u.createdAt >= :since")
    BigDecimal sumCostSince(@Param("since") Instant since);

    // ── Identity-chain scopes (fail-closed budget oracle) ────────────────────────

    /** Total USD spent by one API key since {@code since} (0 when there are no events). */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.apiKeyId = :apiKeyId and u.createdAt >= :since")
    BigDecimal sumCostByApiKeyIdSince(@Param("apiKeyId") UUID apiKeyId, @Param("since") Instant since);

    /** Total USD spent by one user since {@code since}, across all their keys. */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.userId = :userId and u.createdAt >= :since")
    BigDecimal sumCostByUserIdSince(@Param("userId") UUID userId, @Param("since") Instant since);

    /** Total USD spent by one app since {@code since}, across all its users/keys. */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.appId = :appId and u.createdAt >= :since")
    BigDecimal sumCostByAppIdSince(@Param("appId") UUID appId, @Param("since") Instant since);

    /** Total USD spent by one organization since {@code since}, across all apps/users/keys beneath it. */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.orgId = :orgId and u.createdAt >= :since")
    BigDecimal sumCostByOrgIdSince(@Param("orgId") UUID orgId, @Param("since") Instant since);
}
