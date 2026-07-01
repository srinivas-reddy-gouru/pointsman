package io.illg.gateway.identity;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data repository for {@link ApiKey}. The hot lookup is {@link #findByKeyHash(String)} — the
 * L3 (Postgres) tier behind the two-tier identity cache; it runs only on a full cache miss.
 */
public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {

    /** Look up a key by the SHA-256 hash of the presented bearer token (unique). */
    Optional<ApiKey> findByKeyHash(String keyHash);
}
