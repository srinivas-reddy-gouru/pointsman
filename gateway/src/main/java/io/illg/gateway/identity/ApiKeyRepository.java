package io.illg.gateway.identity;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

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
