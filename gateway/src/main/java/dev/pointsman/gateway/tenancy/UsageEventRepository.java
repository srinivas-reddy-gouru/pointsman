package dev.pointsman.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Spring Data repository for the append-only {@link UsageEvent} stream, plus the per-scope spend
 * aggregates that drive fail-closed budget enforcement ({@code LedgerBudgetOracle}) and the admin
 * usage summary.
 *
 * <p>SPEND IS THE SUM OVER UPSTREAM ROWS (V48, ruling R1). A coalesced follower's row and a cache
 * hit's row are deliveries, not provider calls, and both carry zero cost by construction; the
 * {@code origin = 'UPSTREAM'} predicate on every spend sum says so in the query rather than
 * relying on the zero, so a future row shape that carried a cost on a non-upstream row could
 * not double-count silently.
 */
public interface UsageEventRepository extends JpaRepository<UsageEvent, Long> {
    boolean existsByEventId(java.util.UUID eventId);


    /** Total USD spent by one API key since {@code since} (0 when there are no events). */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.apiKeyId = :apiKeyId and u.createdAt >= :since and u.origin = 'UPSTREAM'")
    BigDecimal sumCostByApiKeyIdSince(@Param("apiKeyId") UUID apiKeyId, @Param("since") Instant since);

    /** Total USD spent by one user since {@code since}, across all their keys. */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.userId = :userId and u.createdAt >= :since and u.origin = 'UPSTREAM'")
    BigDecimal sumCostByUserIdSince(@Param("userId") UUID userId, @Param("since") Instant since);

    /** Total USD spent by one app since {@code since}, across all its users/keys. */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.appId = :appId and u.createdAt >= :since and u.origin = 'UPSTREAM'")
    BigDecimal sumCostByAppIdSince(@Param("appId") UUID appId, @Param("since") Instant since);

    /** Total USD spent by one organization since {@code since}, across all apps/users/keys beneath it. */
    @Query("select coalesce(sum(u.costUsd), 0) from UsageEvent u "
            + "where u.orgId = :orgId and u.createdAt >= :since and u.origin = 'UPSTREAM'")
    BigDecimal sumCostByOrgIdSince(@Param("orgId") UUID orgId, @Param("since") Instant since);

    /**
     * The observe "requests" list (P4a): one org's ledger rows, newest first, optionally
     * filtered — rides {@code idx_usage_events_org_created (org_id, created_at)}. The
     * {@code u.orgId = :orgId} predicate IS the tenant boundary of the read side: the
     * controller's authorization decides which org may be ASKED for, this decides which
     * rows can ever come BACK.
     */
    @Query("select u from UsageEvent u where u.orgId = :orgId "
            // the time range is UNCONDITIONAL — the controller substitutes sentinel bounds
            // (EPOCH / far-future) for absent filters, because Postgres cannot type a null
            // Instant bind inside an "(:x is null or …)" guard (works on the test DB, 500s live)
            + "and u.createdAt >= :from and u.createdAt < :to "
            // outcome filter, sentinel-bounded like the time range (no null binds — the H2-vs-PG
            // lesson). coalesce(status,200): a rare null-status row (written by pre-V14 code mid-
            // rolling-deploy) reads as the success it was.
            + "and coalesce(u.status, 200) >= :minStatus and coalesce(u.status, 200) < :maxStatus "
            + "and (:model is null or u.model = :model) "
            + "and (:cacheHit is null or u.cacheHit = :cacheHit) "
            + "order by u.createdAt desc, u.id desc")
    org.springframework.data.domain.Page<UsageEvent> pageForOrg(
            @Param("orgId") UUID orgId,
            @Param("from") Instant from,
            @Param("to") Instant to,
            @Param("minStatus") int minStatus,
            @Param("maxStatus") int maxStatus,
            @Param("model") String model,
            @Param("cacheHit") Boolean cacheHit,
            org.springframework.data.domain.Pageable pageable);
}
