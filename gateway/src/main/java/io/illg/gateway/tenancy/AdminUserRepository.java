package io.illg.gateway.tenancy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link AdminUser} control-plane accounts. */
public interface AdminUserRepository extends JpaRepository<AdminUser, UUID> {

    /** Looks up an account by login name — the entry point for the {@code UserDetailsService}. */
    Optional<AdminUser> findByUsername(String username);

    /** Whether an account with this login name already exists (used by the bootstrap seeder). */
    boolean existsByUsername(String username);
}
