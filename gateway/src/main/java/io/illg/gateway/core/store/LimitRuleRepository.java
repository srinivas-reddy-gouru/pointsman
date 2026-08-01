package io.illg.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Limit-rule rows (V30). NOTHING READS THIS YET - the shape exists and can be stored, that is
 *  all; resolution, composition, counting and enforcement come later. */
public interface LimitRuleRepository extends JpaRepository<LimitRuleEntity, UUID> {
}
