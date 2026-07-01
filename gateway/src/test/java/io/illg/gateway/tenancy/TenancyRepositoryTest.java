package io.illg.gateway.tenancy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the tenancy entities map cleanly to a relational schema and that the repository
 * lookups the auth layer depends on actually work, exercised against the in-memory H2 database the
 * {@code test} profile configures (no Postgres container needed).
 */
@DataJpaTest
@ActiveProfiles("test")
class TenancyRepositoryTest {

    @Autowired
    TenantRepository tenants;

    @Autowired
    AdminAccountRepository users;

    @Autowired
    VirtualKeyRepository keys;

    @Test
    void persistsTenantWithGeneratedUuid() {
        Tenant saved = tenants.save(new Tenant("Acme Corp"));

        assertThat(saved.getId()).isNotNull();
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(tenants.findById(saved.getId())).get()
                .extracting(Tenant::getName).isEqualTo("Acme Corp");
    }

    @Test
    void findsUserByUsername() {
        users.save(new AdminAccount("root", "$2a$hash", Role.ADMIN));

        assertThat(users.existsByUsername("root")).isTrue();
        Optional<AdminAccount> found = users.findByUsername("root");
        assertThat(found).get()
                .satisfies(u -> {
                    assertThat(u.getRole()).isEqualTo(Role.ADMIN);
                    assertThat(u.getTenantId()).isNull();   // global ADMIN
                    assertThat(u.isEnabled()).isTrue();
                });
        assertThat(users.findByUsername("nobody")).isEmpty();
    }

    @Test
    void findsTenantScopedUsersByTenantId() {
        UUID tid = UUID.randomUUID();
        users.save(new AdminAccount("alice", "$2a$hash", Role.TENANT_ADMIN, tid));
        users.save(new AdminAccount("bob", "$2a$hash", Role.VIEWER, tid));
        users.save(new AdminAccount("root", "$2a$hash", Role.ADMIN));   // global — null tenantId

        List<AdminAccount> scoped = users.findByTenantId(tid);
        assertThat(scoped).hasSize(2)
                .extracting(AdminAccount::getUsername).containsExactlyInAnyOrder("alice", "bob");
    }

    @Test
    void findsVirtualKeyByHashWithItsScope() {
        Tenant tenant = tenants.save(new Tenant("Acme Corp"));
        VirtualKey key = new VirtualKey(tenant.getId(), "sha256hash", "ab12cd34", "prod-backend");
        key.setAllowedModels(List.of("gpt-4o-mini", "claude-haiku-4-5"));
        key.setBudgetUsd(new BigDecimal("100.00"));
        key.setRateLimitRpm(600);
        keys.save(key);

        Optional<VirtualKey> found = keys.findByKeyHash("sha256hash");
        assertThat(found).isPresent();
        VirtualKey loaded = found.get();
        assertThat(loaded.getTenantId()).isEqualTo(tenant.getId());
        assertThat(loaded.getKeyPrefix()).isEqualTo("ab12cd34");
        assertThat(loaded.getAllowedModels()).containsExactlyInAnyOrder("gpt-4o-mini", "claude-haiku-4-5");
        assertThat(loaded.getBudgetUsd()).isEqualByComparingTo("100.00");
        assertThat(loaded.getRateLimitRpm()).isEqualTo(600);
    }

    @Test
    void listsKeysByTenant() {
        Tenant a = tenants.save(new Tenant("Tenant A"));
        Tenant b = tenants.save(new Tenant("Tenant B"));
        keys.save(new VirtualKey(a.getId(), "hashA1", "aaaa1111", null));
        keys.save(new VirtualKey(a.getId(), "hashA2", "aaaa2222", null));
        keys.save(new VirtualKey(b.getId(), "hashB1", "bbbb1111", null));

        assertThat(keys.findByTenantId(a.getId())).hasSize(2);
        assertThat(keys.findByTenantId(b.getId())).hasSize(1);
    }

    @Test
    void activeAndModelScopeLogic() {
        VirtualKey unrestricted = new VirtualKey(UUID.randomUUID(), "h", "p", null);
        assertThat(unrestricted.isActive(Instant.now())).isTrue();
        assertThat(unrestricted.allowsModel("anything")).isTrue();

        VirtualKey scoped = new VirtualKey(UUID.randomUUID(), "h2", "p2", null);
        scoped.setAllowedModels(List.of("gpt-4o-mini"));
        assertThat(scoped.allowsModel("gpt-4o-mini")).isTrue();
        assertThat(scoped.allowsModel("gpt-4o")).isFalse();

        VirtualKey revoked = new VirtualKey(UUID.randomUUID(), "h3", "p3", null);
        revoked.setRevoked(true);
        assertThat(revoked.isActive(Instant.now())).isFalse();

        VirtualKey expired = new VirtualKey(UUID.randomUUID(), "h4", "p4", null);
        expired.setExpiresAt(Instant.now().minus(1, ChronoUnit.HOURS));
        assertThat(expired.isActive(Instant.now())).isFalse();
    }
}
