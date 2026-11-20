package dev.pointsman.gateway.core.store;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Limit-rule rows (V30). NOTHING READS THIS YET - the shape exists and can be stored, that is
 *  all; resolution, composition, counting and enforcement come later. */
public interface LimitRuleRepository extends JpaRepository<LimitRuleEntity, UUID> {

    @org.springframework.data.jpa.repository.Query("select r from LimitRuleEntity r where r.scopeId in :scopes and locate(:search, lower(concat(cast(r.id as string), ' ', r.appliesWhen, ' ', r.countBy, ' ', r.amount, ' ', r.action))) > 0 order by case when r.scopeId = :own then 0 else 1 end, r.scopeId, r.id")
    org.springframework.data.domain.Page<LimitRuleEntity> browse(@org.springframework.data.repository.query.Param("scopes") java.util.Collection<UUID> scopes,
            @org.springframework.data.repository.query.Param("own") UUID own,
            @org.springframework.data.repository.query.Param("search") String search, org.springframework.data.domain.Pageable page);

    /** Only shapes on this page can match; same-scope shape uniqueness is enforced by the rule writer. */
    @org.springframework.data.jpa.repository.Query("""
        select distinct a from LimitRuleEntity a, LimitRuleEntity l
        where a.scopeId in :ancestors and l.id in :locals
        and a.appliesWhen = l.appliesWhen and a.countBy = l.countBy and a.amount = l.amount and a.action = l.action
        and a.windowKind = l.windowKind and a.windowCount = l.windowCount and a.windowUnit = l.windowUnit
        and (a.anchorZone = l.anchorZone or (a.anchorZone is null and l.anchorZone is null))
        and (a.anchorResetTime = l.anchorResetTime or (a.anchorResetTime is null and l.anchorResetTime is null))
        and (a.anchorDay = l.anchorDay or (a.anchorDay is null and l.anchorDay is null))
        order by a.id
        """)
    org.springframework.data.domain.Page<LimitRuleEntity> matchingAncestors(@org.springframework.data.repository.query.Param("ancestors") java.util.Collection<UUID> ancestors,
            @org.springframework.data.repository.query.Param("locals") java.util.Collection<UUID> locals, org.springframework.data.domain.Pageable page);

    /** The door's scope reads: one query for a scope (and its ancestors) at a time. */
    java.util.List<LimitRuleEntity> findByScopeIdIn(java.util.Collection<UUID> scopeIds);
}
