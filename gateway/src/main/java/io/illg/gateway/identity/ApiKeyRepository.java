package io.illg.gateway.identity;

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

    /** Look up a key by the SHA-256 hash of the presented bearer token (unique). */
    Optional<ApiKey> findByKeyHash(String keyHash);

    /** All keys under an organization, any status (the admin listing). */
    List<ApiKey> findByOrgId(UUID orgId);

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

    /** Slice 1a — keys under one app (workspace), paginated + searched. Rides {@code idx_api_keys_app}. */
    @Query("select k from ApiKey k where k.appId = :appId "
            + "and (lower(k.keyPrefix) like lower(concat('%', :search, '%')) "
            + "or lower(k.label) like lower(concat('%', :search, '%')))")
    Page<ApiKey> pageByAppId(@Param("appId") UUID appId, @Param("search") String search, Pageable pageable);

    /** Batched per-page key count grouped by org — the roster's Keys column (one grouped scan). */
    @Query("select k.orgId, count(k) from ApiKey k where k.orgId in :orgIds group by k.orgId")
    List<Object[]> countByOrgIdIn(@Param("orgIds") Collection<UUID> orgIds);

    /** Batched per-page key count grouped by app — the apps list's Keys column. */
    @Query("select k.appId, count(k) from ApiKey k where k.appId in :appIds group by k.appId")
    List<Object[]> countByAppIdIn(@Param("appIds") Collection<UUID> appIds);

    /** Hashes of every key under an organization (any status) — the org-mutation fan-out set. */
    @Query("select k.keyHash from ApiKey k where k.orgId = :orgId")
    List<String> findKeyHashesByOrgId(@Param("orgId") UUID orgId);

    /** Hashes of every key under an app (any status) — the app-mutation fan-out set. */
    @Query("select k.keyHash from ApiKey k where k.appId = :appId")
    List<String> findKeyHashesByAppId(@Param("appId") UUID appId);

    /** Hashes of every key under a user (any status) — the user-mutation fan-out set. */
    @Query("select k.keyHash from ApiKey k where k.userId = :userId")
    List<String> findKeyHashesByUserId(@Param("userId") UUID userId);
}
