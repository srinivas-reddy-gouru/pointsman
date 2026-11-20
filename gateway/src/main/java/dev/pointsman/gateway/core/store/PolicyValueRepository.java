package dev.pointsman.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** Rows for {@code policy_value} (V38). Access goes through {@link CoreStore}. */
public interface PolicyValueRepository extends JpaRepository<PolicyValueEntity, UUID> {

    @org.springframework.data.jpa.repository.Query("select p from PolicyValueEntity p where p.scopeId in :scopes and p.key = :key and p.subjectKind = :kind and (p.subjectId = :subject or (p.subjectId is null and :subject is null)) order by p.scopeId, p.id")
    List<PolicyValueEntity> forSubject(@org.springframework.data.repository.query.Param("scopes") List<UUID> scopes,
            @org.springframework.data.repository.query.Param("key") String key, @org.springframework.data.repository.query.Param("kind") String kind,
            @org.springframework.data.repository.query.Param("subject") UUID subject);

    List<PolicyValueEntity> findByScopeId(UUID scopeId);

    List<PolicyValueEntity> findByScopeIdIn(List<UUID> scopeIds);
}
