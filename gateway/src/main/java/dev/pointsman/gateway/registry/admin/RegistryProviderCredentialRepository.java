package dev.pointsman.gateway.registry.admin;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** Sibling outbound keys, read whole on every registry reload (the table is operator-sized). */
public interface RegistryProviderCredentialRepository
        extends JpaRepository<RegistryProviderCredential, UUID> {

    List<RegistryProviderCredential> findByProviderId(UUID providerId);
}
