package dev.pointsman.gateway.identity;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Spring Data repository for {@link App} (an org's workspaces). */
public interface AppRepository extends JpaRepository<App, UUID> {

    /** Apps under an organization (unbounded — invalidation fan-out + legacy callers). */
    List<App> findByOrgId(UUID orgId);

    /**
     * Slice 1a — apps under one org, paginated + name-searched. The {@code org_id} filter rides
     * {@code idx_apps_org}; the sort is whitelisted at the REST layer (name / created_at) and its
     * index is proven by the 100k-child probe (composite {@code (org_id, …)} added if it filesorts).
     */
    @Query("select a from App a where a.orgId = :orgId "
            + "and lower(a.name) like lower(concat('%', :search, '%'))")
    Page<App> pageByOrgId(@Param("orgId") UUID orgId, @Param("search") String search, Pageable pageable);

    /**
     * Batched per-page child count: {@code (orgId, count)} for the visible page's orgs in ONE
     * grouped scan of {@code idx_apps_org} — never a per-row subquery (the roster's Apps column).
     */
    @Query("select a.orgId, count(a) from App a where a.orgId in :orgIds group by a.orgId")
    List<Object[]> countByOrgIdIn(@Param("orgIds") Collection<UUID> orgIds);
}
