package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.core.store.CoreProjector;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-3a's INDISTINGUISHABILITY pin, on real Postgres: a world built by dual-write is a
 * FIXED POINT of the V25 projection. Entities are created at runtime through the old
 * repositories (the listener projects them in the same transactions), the enabled toggle and
 * a membership removal are exercised, and then the V25 file is re-run over the result. If the
 * Java derivation, slug rule, path shape, or any mapping differed from the SQL's by one byte,
 * V25's NOT-EXISTS guards would miss and the re-run would INSERT new rows - so the assertion
 * is simply that every core table is byte-for-byte unchanged.
 *
 * <p>This is the runtime extension of CORE-2c's derivation-agreement pin: that one proved the
 * two derivations agree for rows V25 projected; this one proves rows the LISTENER projected
 * are the rows V25 would have.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Import({CoreProjector.class, CoreDualWriteListener.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DualWriteParityTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired AdminAccountRepository accounts;
    @Autowired WorkspaceMembershipRepository memberships;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager txManager;

    JdbcTemplate jdbc;
    TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(txManager);
    }

    private List<Map<String, Object>> snapshot(String table) {
        return jdbc.queryForList("select * from " + table + " order by id");
    }

    private void rerunV25() {
        try {
            String sql = new String(new ClassPathResource("db/migration/V25__project_identity_into_core.sql")
                    .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            jdbc.execute(sql);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read V25", e);
        }
    }

    @Test
    @DisplayName("a dual-written world is a fixed point of V25: re-running the projection changes nothing")
    void dualWrittenWorldIsFixedPointOfProjection() {
        // runtime creation through every mirrored path, punctuation in names to exercise the slug rule
        UUID orgId = tx.execute(s -> orgs.save(new Organization("Apple, Inc. (US)")).getId());
        UUID appId = tx.execute(s -> apps.save(new App("Health & Fitness App", orgId)).getId());
        tx.execute(s -> accounts.save(new AdminAccount("pg-root", "x", Role.ADMIN, null)).getId());
        tx.execute(s -> accounts.save(new AdminAccount("pg-sarah", "x", Role.TENANT_ADMIN, orgId)).getId());
        UUID viewerId = tx.execute(s ->
                accounts.save(new AdminAccount("pg-meera", "x", Role.VIEWER, orgId)).getId());
        UUID leaverId = tx.execute(s ->
                accounts.save(new AdminAccount("pg-leaver", "x", Role.VIEWER, orgId)).getId());
        UUID keptMembership = tx.execute(s -> memberships.save(
                new WorkspaceMembership(viewerId, appId, WorkspaceRole.WORKSPACE_ADMIN)).getId());
        UUID removedMembership = tx.execute(s -> memberships.save(
                new WorkspaceMembership(leaverId, appId, WorkspaceRole.MEMBER)).getId());

        // the two runtime mutations at HEAD: enabled toggle + membership removal
        tx.executeWithoutResult(s -> {
            AdminAccount meera = accounts.findById(viewerId).orElseThrow();
            meera.setEnabled(false);
            accounts.save(meera);
        });
        tx.executeWithoutResult(s -> memberships.deleteById(removedMembership));

        // the dual-written world, before the projection sees it
        List<Map<String, Object>> scopesBefore = snapshot("scopes");
        List<Map<String, Object>> principalsBefore = snapshot("principals");
        List<Map<String, Object>> grantsBefore = snapshot("grants");

        // sanity: the world is non-trivial, and the cross-engine slug rule agreed
        assertThat(scopesBefore).hasSize(3);          // root + tenant + group
        assertThat(principalsBefore).hasSize(4);
        assertThat(grantsBefore).hasSize(6);          // 4 role grants + 2 membership grants
        Map<String, Object> tenantScope = jdbc.queryForMap(
                "select slug, status from scopes where id = ?", Derivation.orgScopeId(orgId));
        assertThat(tenantScope.get("slug")).isEqualTo(Derivation.slugFor("Apple, Inc. (US)", orgId));
        assertThat(jdbc.queryForObject("select status from principals where id = ?",
                String.class, viewerId)).isEqualTo("SUSPENDED");
        assertThat(jdbc.queryForObject("select revoked_at from grants where id = ?",
                Object.class, Derivation.membershipGrantId(removedMembership))).isNotNull();
        assertThat(jdbc.queryForObject("select revoked_at from grants where id = ?",
                Object.class, Derivation.membershipGrantId(keptMembership))).isNull();

        rerunV25();

        // the fixed point: V25 found nothing to add, nothing to change
        assertThat(snapshot("scopes")).isEqualTo(scopesBefore);
        assertThat(snapshot("principals")).isEqualTo(principalsBefore);
        assertThat(snapshot("grants")).isEqualTo(grantsBefore);
    }
}
