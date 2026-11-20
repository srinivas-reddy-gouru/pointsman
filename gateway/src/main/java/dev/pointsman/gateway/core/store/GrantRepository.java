package dev.pointsman.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Grant rows. The alive query is the hottest read in the system (idx_grants_principal). */
interface GrantRepository extends JpaRepository<GrantEntity, UUID> {

    /** Alive = not revoked and not expired AT THE GIVEN INSTANT - time is a parameter here too. */
    @Query("select g from GrantEntity g where g.principalId = :principalId "
            + "and g.revokedAt is null and (g.expiresAt is null or g.expiresAt > :at)")
    List<GrantEntity> findAlive(@Param("principalId") UUID principalId, @Param("at") Instant at);

    Optional<GrantEntity> findByPrincipalIdAndScopeIdAndRevokedAtIsNull(UUID principalId, UUID scopeId);

    List<GrantEntity> findByScopeIdAndRevokedAtIsNull(UUID scopeId);
}
