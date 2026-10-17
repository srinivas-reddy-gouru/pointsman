package dev.pointsman.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Scope rows. The ancestor fetch is {@code findAllById} - one IN query, never one per ancestor. */
interface ScopeRepository extends JpaRepository<ScopeEntity, UUID> {

    @org.springframework.data.jpa.repository.Query("select s from ScopeEntity s where s.parentId = :parent and locate(:search, lower(concat(s.name, ' ', s.slug))) > 0")
    org.springframework.data.domain.Page<ScopeEntity> browseChildren(@org.springframework.data.repository.query.Param("parent") UUID parent,
            @org.springframework.data.repository.query.Param("search") String search, org.springframework.data.domain.Pageable page);

    @org.springframework.data.jpa.repository.Query("select s from ScopeEntity s where (s.path = :path or s.path like concat(:path, '/%')) and locate(:search, lower(concat(s.name, ' ', s.slug))) > 0")
    org.springframework.data.domain.Page<ScopeEntity> browsePath(@org.springframework.data.repository.query.Param("path") String path,
            @org.springframework.data.repository.query.Param("search") String search, org.springframework.data.domain.Pageable page);

    List<ScopeEntity> findByParentId(UUID parentId);

    Optional<ScopeEntity> findByParentIdAndSlug(UUID parentId, String slug);

    Optional<ScopeEntity> findByParentIdIsNull();

    boolean existsByKind(String kind);
}
