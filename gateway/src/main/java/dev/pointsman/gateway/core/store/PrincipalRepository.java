package dev.pointsman.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/** Principal rows. */
interface PrincipalRepository extends JpaRepository<PrincipalEntity, UUID> {

    Optional<PrincipalEntity> findByTenantIdAndEmail(UUID tenantId, String email);

    Optional<PrincipalEntity> findByTenantIdIsNullAndEmail(String email);
}
