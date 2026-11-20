package dev.pointsman.gateway.tenancy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the {@link AdminAccount} mapping + the repository lookups the control-plane login depends
 * on, against the in-memory H2 database the {@code test} profile configures. (The legacy Tenant /
 * VirtualKey halves of this test died at the cutover; the identity-chain entities have their own
 * Postgres-backed suites in {@code dev.pointsman.gateway.identity}.)
 */
@DataJpaTest
@ActiveProfiles("test")
class TenancyRepositoryTest {

    @Autowired
    AdminAccountRepository users;

    @Test
    void findsUserByUsername() {
        users.save(new AdminAccount("root", "$2a$hash", Role.ADMIN));

        assertThat(users.existsByUsername("root")).isTrue();
        Optional<AdminAccount> found = users.findByUsername("root");
        assertThat(found).get()
                .satisfies(u -> {
                    assertThat(u.getRole()).isEqualTo(Role.ADMIN);
                    assertThat(u.getOrgId()).isNull();   // global ADMIN
                    assertThat(u.isEnabled()).isTrue();
                });
        assertThat(users.findByUsername("nobody")).isEmpty();
    }

    @Test
    void findsOrgScopedAccountsByOrgId() {
        UUID oid = UUID.randomUUID();
        users.save(new AdminAccount("alice", "$2a$hash", Role.TENANT_ADMIN, oid));
        users.save(new AdminAccount("bob", "$2a$hash", Role.VIEWER, oid));
        users.save(new AdminAccount("root", "$2a$hash", Role.ADMIN));   // global — null orgId

        List<AdminAccount> scoped = users.findByOrgId(oid);
        assertThat(scoped).hasSize(2)
                .extracting(AdminAccount::getUsername).containsExactlyInAnyOrder("alice", "bob");
    }
}
