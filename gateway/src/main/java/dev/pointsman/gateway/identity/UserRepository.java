package dev.pointsman.gateway.identity;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Spring Data repository for the limit-bearing {@link User}. The resolver fetches a user's limits by
 * id (the authoritative-on-key D3 model: flat fetch, no joins) on an L3 cache miss only.
 */
public interface UserRepository extends JpaRepository<User, UUID> {

    interface EmailRow { UUID getId(); String getEmail(); }
    @Query("select u.id as id,u.email as email from User u where u.appId = :app and lower(u.email) in :emails")
    Page<EmailRow> lookupEmails(@Param("app") UUID app,@Param("emails") Collection<String> emails,Pageable page);

    /** Users under an organization (unbounded — legacy/fan-out callers). */
    List<User> findByOrgId(UUID orgId);

    /** Users under an app (unbounded). */
    List<User> findByAppId(UUID appId);

    /**
     * Slice 1b — users under one app, paginated + email-searched. Rides {@code idx_users_app}; sort is
     * whitelisted (email / created_at) at the REST layer, its index proven by the 100k-child probe
     * (composite {@code (app_id, …)} in V19). {@code email} is NULLABLE, so coalesce it to '' before
     * the LIKE — otherwise a null-email user drops out of the un-searched list ('' LIKE '%%' is true).
     * (search is always a concrete string; binding null makes PG infer bytea → lower(bytea) fails.)
     */
    @Query("select u from User u where u.appId = :appId "
            + "and coalesce(lower(u.email), '') like lower(concat('%', :search, '%'))")
    Page<User> pageByAppId(@Param("appId") UUID appId, @Param("search") String search, Pageable pageable);

    /** Slice 1b — users under one org (app-scoped + org-direct users), paginated + email-searched. */
    @Query("select u from User u where u.orgId = :orgId "
            + "and coalesce(lower(u.email), '') like lower(concat('%', :search, '%'))")
    Page<User> pageByOrgId(@Param("orgId") UUID orgId, @Param("search") String search, Pageable pageable);

    /** Batched per-page user count grouped by app — the apps list's live Users column (1a's placeholder). */
    @Query("select u.appId, count(u) from User u where u.appId in :appIds group by u.appId")
    List<Object[]> countByAppIdIn(@Param("appIds") Collection<UUID> appIds);

    /** Batched per-page user count grouped by org — the org roster's live Users column. */
    @Query("select u.orgId, count(u) from User u where u.orgId in :orgIds group by u.orgId")
    List<Object[]> countByOrgIdIn(@Param("orgIds") Collection<UUID> orgIds);
}
