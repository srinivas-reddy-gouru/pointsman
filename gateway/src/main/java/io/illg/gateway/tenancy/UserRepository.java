package io.illg.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link User} control-plane accounts. */
public interface UserRepository extends JpaRepository<User, UUID> {

    /** Looks up an account by login name — the entry point for the {@code UserDetailsService}. */
    Optional<User> findByUsername(String username);

    /** Whether an account with this login name already exists (used by the bootstrap seeder). */
    boolean existsByUsername(String username);

    /** Lists all accounts scoped to a given tenant (TENANT_ADMIN + VIEWER members). */
    List<User> findByTenantId(UUID tenantId);
}
