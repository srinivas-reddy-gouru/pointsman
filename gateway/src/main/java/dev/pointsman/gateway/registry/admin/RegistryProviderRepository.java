package dev.pointsman.gateway.registry.admin;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * Control-plane access to the {@code providers} table. Referenced only by the admin path and the
 * registry reload (the plane-separation invariant — same fence as {@link RegistryModelRepository}).
 */
public interface RegistryProviderRepository extends JpaRepository<RegistryProvider, UUID> {
    long countByEnabledTrue();

    @org.springframework.data.jpa.repository.Query("""
            select p from RegistryProvider p
            where locate(:search, lower(concat(p.name, ' ', p.adapterType, ' ', coalesce(p.baseUrl, '')))) > 0
            order by p.name, p.id
            """)
    org.springframework.data.domain.Page<RegistryProvider> browse(
            @org.springframework.data.repository.query.Param("search") String search,
            org.springframework.data.domain.Pageable pageable);

    Optional<RegistryProvider> findByName(String name);
}
