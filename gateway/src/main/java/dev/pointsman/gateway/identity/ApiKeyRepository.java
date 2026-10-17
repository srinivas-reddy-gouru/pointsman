package dev.pointsman.gateway.identity;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data repository for {@link ApiKey}. The hot lookup is {@link #findByKeyHash(String)} — the
 * L3 (Postgres) tier behind the two-tier identity cache; it runs only on a full cache miss.
 *
 * <p>The {@code findKeyHashes…} projections are the <b>invalidation fan-out enumeration</b>: a parent
 * mutation (org/app/user) must evict the cached bundle of every key beneath it, and because D3 copies the
 * full chain onto each key row, "every key beneath an org" is one indexed scan of a denormalized column
 * ({@code idx_api_keys_org/app/user} in V1) — no join through apps/users. Deliberately unfiltered by
 * status: a revoked key's bundle may be cached too, and evicting it is harmless.
 */
public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {

    interface LabelRow { UUID getId(); String getLabel(); @com.fasterxml.jackson.annotation.JsonProperty("key_prefix") String getKeyPrefix(); }
    @Query("select k.id as id, k.label as label, k.keyPrefix as keyPrefix from ApiKey k where k.orgId = :org and k.id in :ids")
    List<LabelRow> labels(@Param("org") UUID org, @Param("ids") java.util.Collection<UUID> ids);

    /** Look up a key by the SHA-256 hash of the presented bearer token (unique). */
    Optional<ApiKey> findByKeyHash(String keyHash);

    /** All keys under an organization, any status (the admin listing). */
    List<ApiKey> findByOrgId(UUID orgId);

    @Query("select k from ApiKey k where k.orgId = :orgId "
            + "and (:unclassified = false or k.kind = dev.pointsman.gateway.identity.KeyKind.UNCLASSIFIED) "
            + "and locate(:search, lower(concat(coalesce(k.keyPrefix, ''), ' ', coalesce(k.label, '')))) > 0")
    Page<ApiKey> browseByOrg(@Param("orgId") UUID orgId, @Param("search") String search,
                            @Param("unclassified") boolean unclassified, Pageable pageable);

    long countByOrgIdAndKind(UUID orgId, KeyKind kind);

    /** All keys under a workspace (app), any status — the workspace-scoped admin listing. */
    List<ApiKey> findByAppId(UUID appId);

    /**
     * Slice 1a — keys under one org, paginated + searched (key_prefix or label, case-insensitive).
     * The {@code org_id} filter rides {@code idx_api_keys_org}; sort is whitelisted to created_at
     * (index-backed) at the REST layer — a 100k-key parent must never filesort.
     */
    @Query("select k from ApiKey k where k.orgId = :orgId "
            + "and (lower(k.keyPrefix) like lower(concat('%', :search, '%')) "
            + "or lower(k.label) like lower(concat('%', :search, '%')))")
    Page<ApiKey> pageByOrgId(@Param("orgId") UUID orgId, @Param("search") String search, Pageable pageable);

    /**
     * Slice 1b — an app's STANDALONE (service) keys: scoped to the app AND {@code user_id IS NULL}.
     * A key attributed to a user has its one home under that user (D3 chain sets app_id too), so it
     * must NOT also surface in the app's "standalone keys" view — that would show a key with a user
     * under a "no user" heading and give it two homes in the drill. Rides the partial index
     * {@code idx_api_keys_app_standalone_created (app_id, created_at) WHERE user_id IS NULL} (V19), so
     * the ordered page stays O(page) even when the app has 100k attributed keys and a handful of
     * standalone ones — a plain {@code (app_id, created_at)} scan would filesort past every attributed row.
     */
    @Query("select k from ApiKey k where k.appId = :appId and k.userId is null "
            + "and (lower(k.keyPrefix) like lower(concat('%', :search, '%')) "
            + "or lower(k.label) like lower(concat('%', :search, '%')))")
    Page<ApiKey> pageStandaloneByAppId(@Param("appId") UUID appId, @Param("search") String search, Pageable pageable);

    /** Slice 1b — keys attributed to one user (the user's keys leaf), paginated + searched. Rides
     *  {@code idx_api_keys_user}; created_at sort proven by the probe (composite in V19). */
    @Query("select k from ApiKey k where k.userId = :userId "
            + "and (lower(k.keyPrefix) like lower(concat('%', :search, '%')) "
            + "or lower(k.label) like lower(concat('%', :search, '%')))")
    Page<ApiKey> pageByUserId(@Param("userId") UUID userId, @Param("search") String search, Pageable pageable);

    /** Batched per-page key count grouped by org — the roster's Keys column (one grouped scan). */
    @Query("select k.orgId, count(k) from ApiKey k where k.orgId in :orgIds group by k.orgId")
    List<Object[]> countByOrgIdIn(@Param("orgIds") Collection<UUID> orgIds);

    /** Batched per-page key count grouped by app — the apps list's Keys column. */
    @Query("select k.appId, count(k) from ApiKey k where k.appId in :appIds group by k.appId")
    List<Object[]> countByAppIdIn(@Param("appIds") Collection<UUID> appIds);

    /** Batched per-page key count grouped by user — the users list's Keys column (Slice 1b). */
    @Query("select k.userId, count(k) from ApiKey k where k.userId in :userIds group by k.userId")
    List<Object[]> countByUserIdIn(@Param("userIds") Collection<UUID> userIds);

    /**
     * A tenant default model's reach over the organisation's keys of one status: how many there are, how many have no
     * default of their own (they use the tenant's), and how many refuse a request with no model by their own override.
     * One aggregate over idx_api_keys_org (16 Oct 2026).
     */
    @Query("select count(k), coalesce(sum(case when k.defaultModel is null then 1 else 0 end), 0), "
            + "coalesce(sum(case when k.resolutionOmittedModel = 'refuse' then 1 else 0 end), 0) "
            + "from ApiKey k where k.orgId = :orgId and k.status = :status")
    List<Object[]> defaultModelReach(@Param("orgId") UUID orgId, @Param("status") KeyStatus status);

    /** Hashes of every key under an organization (any status) — the org-mutation fan-out set. */
    @Query("select k.keyHash from ApiKey k where k.orgId = :orgId")
    List<String> findKeyHashesByOrgId(@Param("orgId") UUID orgId);

    /** Hashes of every key under an app (any status) — the app-mutation fan-out set. */
    @Query("select k.keyHash from ApiKey k where k.appId = :appId")
    List<String> findKeyHashesByAppId(@Param("appId") UUID appId);

    /** Hashes of every key under a user (any status) — the user-mutation fan-out set. */
    @Query("select k.keyHash from ApiKey k where k.userId = :userId")
    List<String> findKeyHashesByUserId(@Param("userId") UUID userId);

    /** Hashes of every PERSONAL key bounded by an account (any status) — the owner-mutation
     *  fan-out set (V34 enforcement: disable/enable bites on the next request, not a TTL). */
    @Query("select k.keyHash from ApiKey k where k.ownerAccountId = :accountId")
    List<String> findKeyHashesByOwnerAccountId(@Param("accountId") UUID accountId);
}
