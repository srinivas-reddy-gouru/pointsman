package dev.pointsman.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** Rows for {@code policy_value} (V38). Access goes through {@link CoreStore}. */
public interface PolicyValueRepository extends JpaRepository<PolicyValueEntity, UUID> {

    List<PolicyValueEntity> findByScopeId(UUID scopeId);

    List<PolicyValueEntity> findByScopeIdIn(List<UUID> scopeIds);
}
