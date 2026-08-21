package dev.pointsman.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Scope rows. The ancestor fetch is {@code findAllById} - one IN query, never one per ancestor. */
interface ScopeRepository extends JpaRepository<ScopeEntity, UUID> {

    List<ScopeEntity> findByParentId(UUID parentId);

    Optional<ScopeEntity> findByParentIdAndSlug(UUID parentId, String slug);

    Optional<ScopeEntity> findByParentIdIsNull();

    boolean existsByKind(String kind);
}
