package dev.pointsman.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Limit-rule rows (V30). NOTHING READS THIS YET - the shape exists and can be stored, that is
 *  all; resolution, composition, counting and enforcement come later. */
public interface LimitRuleRepository extends JpaRepository<LimitRuleEntity, UUID> {

    /** The door's scope reads: one query for a scope (and its ancestors) at a time. */
    java.util.List<LimitRuleEntity> findByScopeIdIn(java.util.Collection<UUID> scopeIds);
}
