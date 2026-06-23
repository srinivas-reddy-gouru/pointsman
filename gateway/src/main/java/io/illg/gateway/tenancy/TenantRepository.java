package io.illg.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Spring Data repository for {@link Tenant} control-plane rows. */
public interface TenantRepository extends JpaRepository<Tenant, UUID> {
}
