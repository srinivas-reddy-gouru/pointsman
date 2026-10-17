package dev.pointsman.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link AdminAccount} control-plane accounts. */
public interface AdminAccountRepository extends JpaRepository<AdminAccount, UUID> {

    interface NameRow { UUID getId(); String getUsername(); }
    @org.springframework.data.jpa.repository.Query("select a.id as id, a.username as username from AdminAccount a where a.username in :names")
    List<NameRow> lookupNames(@org.springframework.data.repository.query.Param("names") java.util.Collection<String> names);

    @org.springframework.data.jpa.repository.Query("select a from AdminAccount a where "
            + "locate(:search, lower(concat(a.username, ' ', cast(a.id as string)))) > 0")
    org.springframework.data.domain.Page<AdminAccount> browse(
            @org.springframework.data.repository.query.Param("search") String search,
            org.springframework.data.domain.Pageable pageable);

    /** Looks up an account by login name — the entry point for the {@code UserDetailsService}. */
    Optional<AdminAccount> findByUsername(String username);

    /** Whether an account with this login name already exists (used by the bootstrap seeder). */
    boolean existsByUsername(String username);

    /** Stable lock order serializes deactivation decisions, including two concurrent admins. */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select a from AdminAccount a where a.role = dev.pointsman.gateway.tenancy.Role.ADMIN and a.orgId is null order by a.id")
    List<AdminAccount> lockGlobalAdministrators();

    /** Lists all accounts scoped to a given org (TENANT_ADMIN + VIEWER members). */
    List<AdminAccount> findByOrgId(UUID orgId);
}
