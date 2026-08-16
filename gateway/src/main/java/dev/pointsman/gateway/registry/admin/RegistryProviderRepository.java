package dev.pointsman.gateway.registry.admin;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * Control-plane access to the {@code providers} table. Referenced only by the admin path and the
 * registry reload (the plane-separation invariant — same fence as {@link RegistryModelRepository}).
 */
public interface RegistryProviderRepository extends JpaRepository<RegistryProvider, UUID> {

    Optional<RegistryProvider> findByName(String name);
}
