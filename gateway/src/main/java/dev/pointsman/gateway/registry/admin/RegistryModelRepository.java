package dev.pointsman.gateway.registry.admin;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Control-plane access to the {@code models} table. Referenced ONLY by the registry admin path and
 * {@code ModelRegistry.reload()} — never by anything on the request hot path (the plane-separation
 * invariant, pinned by the registry architecture test).
 */
public interface RegistryModelRepository extends JpaRepository<RegistryModel, UUID> {

    Optional<RegistryModel> findByProviderIdAndModelId(java.util.UUID providerId, String modelId);

    /** The reload read: disabled rows are invisible to the data plane by construction. */
    List<RegistryModel> findAllByEnabledTrue();
}
