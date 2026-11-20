package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.grant.Grant;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.principal.PrincipalRef;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-2a: the projection proven against real Postgres. The old-world fixture is inserted
 * with raw SQL (never by importing identity classes - the wall stays), then the V25 file is
 * executed directly, which is also what makes idempotence a natural second call. Flyway has
 * already run the file once at boot against empty tables; these tests re-run it against a
 * populated old world, exactly the shape an existing installation upgrades through.
 *
 * <p>Every role mapping is asserted individually, because each is a separate hypothesis the
 * CORE-2b shadow will test - a pin here failing later means the PROJECTION's claim changed,
 * not that the comparator broke.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Import(CoreStore.class)
class ProjectionTest {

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

    private static final Instant AT = Instant.parse("2030-01-01T00:00:00Z");

    @Autowired CoreStore store;
    @Autowired DataSource dataSource;
    @Autowired org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager em;

    JdbcTemplate jdbc;

    UUID orgId;
    UUID appId;
    UUID globalAdminId;
    UUID tenantAdminId;
    UUID viewerId;
    UUID disabledId;
    UUID wsAdminMembershipId;
    UUID memberMembershipId;

    @BeforeEach
    void oldWorldFixture() {
        jdbc = new JdbcTemplate(dataSource);
        orgId = UUID.randomUUID();
        appId = UUID.randomUUID();
        globalAdminId = UUID.randomUUID();
        tenantAdminId = UUID.randomUUID();
        viewerId = UUID.randomUUID();
        disabledId = UUID.randomUUID();
        wsAdminMembershipId = UUID.randomUUID();
        memberMembershipId = UUID.randomUUID();

        jdbc.update("insert into organizations (id, name, status) values (?, 'Apple Inc.', 'ACTIVE')", orgId);
        jdbc.update("insert into apps (id, org_id, name, status) values (?, ?, 'Health App', 'ACTIVE')",
                appId, orgId);
        jdbc.update("insert into admin_accounts (id, username, password_hash, role, org_id, enabled) "
                + "values (?, 'root-admin', 'x', 'ADMIN', null, true)", globalAdminId);
        jdbc.update("insert into admin_accounts (id, username, password_hash, role, org_id, enabled) "
                + "values (?, 'sarah', 'x', 'TENANT_ADMIN', ?, true)", tenantAdminId, orgId);
        jdbc.update("insert into admin_accounts (id, username, password_hash, role, org_id, enabled) "
                + "values (?, 'meera', 'x', 'VIEWER', ?, true)", viewerId, orgId);
        jdbc.update("insert into admin_accounts (id, username, password_hash, role, org_id, enabled) "
                + "values (?, 'gone', 'x', 'VIEWER', ?, false)", disabledId, orgId);
        jdbc.update("insert into workspace_memberships (id, account_id, workspace_id, workspace_role) "
                + "values (?, ?, ?, 'WORKSPACE_ADMIN')", wsAdminMembershipId, tenantAdminId, appId);
        jdbc.update("insert into workspace_memberships (id, account_id, workspace_id, workspace_role) "
                + "values (?, ?, ?, 'MEMBER')", memberMembershipId, viewerId, appId);
    }

    private void runProjection() {
        try {
            String sql = new String(new ClassPathResource("db/migration/V25__project_identity_into_core.sql")
                    .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            jdbc.execute(sql);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read V25", e);
        }
    }

    private UUID scopeIdOf(String kind, UUID sourceId) {
        String seed = kind.equals("org") ? "scope:org:" + sourceId : "scope:app:" + sourceId;
        return jdbc.queryForObject("select cast(md5(?) as uuid)", UUID.class, seed);
    }

    @Test
    @DisplayName("a representative old world projects to the expected new-world shape, every role mapping asserted individually")
    void representativeFixtureProjects() {
        runProjection();
        UUID tenantScope = scopeIdOf("org", orgId);
        UUID groupScope = scopeIdOf("app", appId);

        ScopeRef tenant = store.findScope(tenantScope).orElseThrow();
        assertThat(tenant.kind()).isEqualTo(ScopeRef.Kind.TENANT);
        ScopePath groupPath = store.loadPath(groupScope).orElseThrow();
        assertThat(groupPath.fromTargetToRoot()).hasSize(3);
        assertThat(groupPath.tenantId()).isEqualTo(tenantScope);

        // slug: lowercased, non-slug chars collapsed, id-prefix suffix
        String slug = jdbc.queryForObject("select slug from scopes where id = ?", String.class, tenantScope);
        assertThat(slug).isEqualTo("apple-inc-" + orgId.toString().substring(0, 8));

        // principals reuse the account id; enabled=false projects to SUSPENDED
        assertThat(store.findPrincipal(globalAdminId).orElseThrow().tenantId()).isNull();
        assertThat(store.findPrincipal(tenantAdminId).orElseThrow().tenantId()).isEqualTo(tenantScope);
        assertThat(store.findPrincipal(disabledId).orElseThrow().status())
                .isEqualTo(PrincipalRef.Status.SUSPENDED);

        // each mapping, individually - these are the hypotheses CORE-2b tests
        assertThat(store.aliveGrantsFor(globalAdminId, AT))
                .as("ADMIN (org null) -> OWNER at the root")
                .anySatisfy(g -> {
                    assertThat(g.role()).isEqualTo(Role.OWNER);
                    assertThat(g.scopeId()).isEqualTo(store.loadPath(tenantScope).orElseThrow().root().id());
                });
        assertThat(store.aliveGrantsFor(tenantAdminId, AT))
                .as("TENANT_ADMIN -> ADMIN at the org scope")
                .anySatisfy(g -> {
                    assertThat(g.role()).isEqualTo(Role.ADMIN);
                    assertThat(g.scopeId()).isEqualTo(tenantScope);
                });
        assertThat(store.aliveGrantsFor(viewerId, AT))
                .as("VIEWER -> VIEWER at the org scope")
                .anySatisfy(g -> {
                    assertThat(g.role()).isEqualTo(Role.VIEWER);
                    assertThat(g.scopeId()).isEqualTo(tenantScope);
                });
        assertThat(store.aliveGrantsFor(tenantAdminId, AT))
                .as("WORKSPACE_ADMIN membership -> ADMIN at the app scope")
                .anySatisfy(g -> {
                    assertThat(g.role()).isEqualTo(Role.ADMIN);
                    assertThat(g.scopeId()).isEqualTo(groupScope);
                });
        assertThat(store.aliveGrantsFor(viewerId, AT))
                .as("MEMBER membership -> DEVELOPER at the app scope")
                .anySatisfy(g -> {
                    assertThat(g.role()).isEqualTo(Role.DEVELOPER);
                    assertThat(g.scopeId()).isEqualTo(groupScope);
                });
    }

    @Test
    @DisplayName("the projection is idempotent: a second run changes nothing")
    void idempotentUnderSecondRun() {
        runProjection();
        Map<String, Object> before = jdbc.queryForMap(
                "select (select count(*) from scopes) s, (select count(*) from principals) p, "
                        + "(select count(*) from grants) g");
        runProjection();
        Map<String, Object> after = jdbc.queryForMap(
                "select (select count(*) from scopes) s, (select count(*) from principals) p, "
                        + "(select count(*) from grants) g");
        assertThat(after).as("re-running recognises everything it already wrote").isEqualTo(before);
    }

    @Test
    @DisplayName("projected paths equal the application's own construction, not a hand-written expectation")
    void pathsMatchApplicationConstruction() {
        runProjection();
        UUID tenantScope = scopeIdOf("org", orgId);
        UUID groupScope = scopeIdOf("app", appId);
        String tenantPath = jdbc.queryForObject("select path from scopes where id = ?", String.class, tenantScope);
        String groupPathCol = jdbc.queryForObject("select path from scopes where id = ?", String.class, groupScope);

        // the migration's construction rule equals CoreStore's: parent path + '/' + own id
        assertThat(groupPathCol).isEqualTo(tenantPath + "/" + groupScope);

        // and the application, creating a sibling beside the projected scope, produces the
        // same shape - the two writers agree by demonstration, not by convention
        ScopeRef sibling = store.createScope(tenantScope, ScopeRef.Kind.GROUP, "Sibling", "sibling", null, AT);
        em.flush();   // the JPA save is buffered; raw SQL below needs it on the wire
        String siblingPath = jdbc.queryForObject("select path from scopes where id = ?", String.class, sibling.id());
        assertThat(siblingPath).isEqualTo(tenantPath + "/" + sibling.id());
        assertThat(store.loadPath(groupScope).orElseThrow().fromTargetToRoot())
                .extracting(ScopeRef::id)
                .containsExactly(groupScope, tenantScope,
                        store.loadPath(tenantScope).orElseThrow().root().id());
    }

    @Test
    @DisplayName("orphaned rows are skipped and counted, never guessed at")
    void orphanSkippedNotCrashed() {
        UUID orphanApp = UUID.randomUUID();
        UUID orphanMembership = UUID.randomUUID();
        jdbc.update("insert into apps (id, org_id, name, status) values (?, null, 'Orphan', 'ACTIVE')", orphanApp);
        jdbc.update("insert into workspace_memberships (id, account_id, workspace_id, workspace_role) "
                + "values (?, ?, ?, 'MEMBER')", orphanMembership, viewerId, orphanApp);
        runProjection();
        assertThat(jdbc.queryForObject("select count(*) from scopes where name = 'Orphan'", Integer.class))
                .as("an app with no organization projects to nothing").isZero();
        List<Grant> viewerGrants = store.aliveGrantsFor(viewerId, AT);
        assertThat(viewerGrants).as("the orphaned membership grants nothing")
                .noneSatisfy(g -> assertThat(g.scopeId())
                        .isEqualTo(scopeIdOf("app", orphanApp)));
    }
}
