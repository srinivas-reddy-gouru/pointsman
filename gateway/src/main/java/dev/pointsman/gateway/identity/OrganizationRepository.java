package dev.pointsman.gateway.identity;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

/** Spring Data repository for {@link Organization} (the tenant roster). */
public interface OrganizationRepository extends JpaRepository<Organization, UUID> {

    interface NameRow { UUID getId(); String getName(); }
    @Query("select o.id as id, o.name as name from Organization o where lower(o.name) in :names")
    Page<NameRow> lookupNames(@Param("names") java.util.Collection<String> names, Pageable page);

    /**
     * Slice 1a — the paginated, searchable roster. The org roster is the one UNSCOPED list (ADMIN
     * only). {@code search} null/blank returns all; otherwise a case-insensitive name contains. The
     * sort rides in the {@link Pageable} and is whitelisted to index-backable columns at the REST
     * layer (name / created_at) so a large roster never filesorts unboundedly.
     */
    // NOTE: {@code search} is always a concrete string ("" = match all). Binding null makes
    // Postgres infer the param as bytea → "lower(bytea) does not exist" (H2 tolerates it, PG does
    // not — a live-PG-only divergence). The empty-string default keeps LIKE '%%' index-plannable.
    @Query("select o from Organization o "
            + "where lower(o.name) like lower(concat('%', :search, '%'))")
    Page<Organization> search(@Param("search") String search, Pageable pageable);
}
