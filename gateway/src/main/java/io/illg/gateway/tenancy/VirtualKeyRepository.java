package io.illg.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link VirtualKey} data-plane credentials. */
public interface VirtualKeyRepository extends JpaRepository<VirtualKey, UUID> {

    /**
     * Looks a key up by the SHA-256 hash of the presented bearer token. This is the single
     * hot-path read performed by the {@code VirtualKeyAuthFilter} on every {@code /v1/**} request
     * (Week&nbsp;4 step&nbsp;3); the {@code key_hash} column is uniquely indexed.
     */
    Optional<VirtualKey> findByKeyHash(String keyHash);

    /** All keys owned by a tenant — for the admin "list keys" view. */
    List<VirtualKey> findByTenantId(UUID tenantId);
}
