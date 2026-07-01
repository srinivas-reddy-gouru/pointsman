package io.illg.gateway.identity;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Spring Data repository for {@link Organization} (control-plane; low volume). */
public interface OrganizationRepository extends JpaRepository<Organization, UUID> {
}
