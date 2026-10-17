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
    boolean existsByModelId(String modelId);

    @org.springframework.data.jpa.repository.Query("select count(m) from RegistryModel m, RegistryProvider p where m.providerId = p.id and m.enabled = true and p.enabled = true")
    long countEnabledPairs();

    @org.springframework.data.jpa.repository.Query("""
            select m from RegistryModel m, RegistryProvider p where m.providerId = p.id
            and (:enabledOnly = false or (m.enabled = true and p.enabled = true))
            and locate(:search, lower(concat(m.modelId, ' ', p.name, ' ', coalesce(m.family, '')))) > 0
            order by p.name, m.modelId, m.id
            """)
    org.springframework.data.domain.Page<RegistryModel> browse(
            @org.springframework.data.repository.query.Param("search") String search,
            @org.springframework.data.repository.query.Param("enabledOnly") boolean enabledOnly,
            org.springframework.data.domain.Pageable pageable);

    @org.springframework.data.jpa.repository.Query("select distinct m.modelId from RegistryModel m, RegistryProvider p where m.providerId = p.id and p.enabled = true and m.enabled = true and m.modelId in :ids")
    List<String> availableIds(@org.springframework.data.repository.query.Param("ids") java.util.Collection<String> ids);

    List<RegistryModel> findByModelIdIn(java.util.Collection<String> ids);

    interface ProviderCount { UUID getProviderId(); long getTotal(); }
    @org.springframework.data.jpa.repository.Query("select m.providerId as providerId, count(m) as total from RegistryModel m where m.providerId in :ids group by m.providerId")
    List<ProviderCount> countForProviders(@org.springframework.data.repository.query.Param("ids") java.util.Collection<UUID> ids);

    Optional<RegistryModel> findByProviderIdAndModelId(java.util.UUID providerId, String modelId);

    /** The reload read: disabled rows are invisible to the data plane by construction. */
    List<RegistryModel> findAllByEnabledTrue();
}
