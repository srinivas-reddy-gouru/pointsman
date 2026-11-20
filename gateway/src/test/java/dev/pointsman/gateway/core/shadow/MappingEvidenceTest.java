package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.WorkspaceMembership;
import dev.pointsman.gateway.tenancy.WorkspaceMembershipRepository;
import dev.pointsman.gateway.tenancy.WorkspaceRole;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-2c: the mapping evidence, produced deliberately rather than hoped for. The fast suite
 * structurally cannot compare (H2 never runs V25), so THIS context boots the full app on real
 * Postgres, creates the old-world cast at runtime, re-runs the V25 projection over it (the
 * exact upgrade path), and drives every one of the five mapping hypotheses through the REAL
 * gates over HTTP - in both directions, allowed and refused - reading the shadow's counters
 * after each flow. The promotion criterion's second number (comparable coverage) is produced
 * here: every case below must be a comparison that actually happened, and the disagreement
 * count across all of them must be zero.
 *
 * <p>Also here: the DERIVATION-AGREEMENT pin. V25 derives scope ids in SQL and ShadowAuthz
 * recomputes the same derivation in Java. If the two ever drift, every comparison quietly
 * reports NOT_COMPARABLE and the tallies look healthy while proving nothing - a benign-looking
 * outcome masking a broken bridge. The pin asserts the Java derivation equals the id V25
 * actually wrote for the same source row; the mutation is one seed string on either side.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class MappingEvidenceTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired WorkspaceMembershipRepository memberships;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MeterRegistry meters;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;

    UUID orgA, orgB;
    UUID wsX, wsZ;
    UUID inviteeId;

    @BeforeEach
    void oldWorldCastThenProject() throws Exception {
        jdbc = new JdbcTemplate(dataSource);
        // clean both worlds (order matters: grants/principals/scopes reference nothing old)
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        jdbc.update("delete from scopes");
        memberships.deleteAll();
        apps.deleteAll();
        orgs.deleteAll();
        accounts.deleteAll();

        orgA = orgs.save(new Organization("Org A")).getId();
        orgB = orgs.save(new Organization("Org B")).getId();
        wsX = apps.save(new App("ws-x", orgA)).getId();
        wsZ = apps.save(new App("ws-z", orgB)).getId();
        String pw = passwordEncoder.encode("pw");
        accounts.save(new AdminAccount("root-admin", pw, Role.ADMIN));
        accounts.save(new AdminAccount("ta-a", pw, Role.TENANT_ADMIN, orgA));
        accounts.save(new AdminAccount("viewer-a", pw, Role.VIEWER, orgA));
        AdminAccount wsAdmin = accounts.save(new AdminAccount("wsadmin-x", pw, Role.VIEWER, orgA));
        AdminAccount member = accounts.save(new AdminAccount("member-x", pw, Role.VIEWER, orgA));
        inviteeId = accounts.save(new AdminAccount("invitee", pw, Role.VIEWER, orgA)).getId();
        memberships.save(new WorkspaceMembership(wsAdmin.getId(), wsX, WorkspaceRole.WORKSPACE_ADMIN));
        memberships.save(new WorkspaceMembership(member.getId(), wsX, WorkspaceRole.MEMBER));

        // project the cast - the exact path an existing installation upgrades through
        String v25 = new String(new ClassPathResource(
                "db/migration/V25__project_identity_into_core.sql").getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        jdbc.execute(v25);
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private double count(String outcome) {
        return meters.counter("pointsman.shadow.authz.comparisons", "outcome", outcome).count();
    }

    /** Runs a flow and asserts it produced at least one COMPARABLE comparison and zero disagreements. */
    private void comparably(Runnable flow, String hypothesis) {
        double agreeBefore = count("agree");
        double disagreeBefore = count("disagree");
        flow.run();
        assertThat(count("agree"))
                .as("%s: the comparison must actually have happened (comparable coverage)", hypothesis)
                .isGreaterThan(agreeBefore);
        assertThat(count("disagree"))
                .as("%s: zero disagreements - a rise here falsifies the mapping", hypothesis)
                .isEqualTo(disagreeBefore);
    }

    // -- the five hypotheses, each through the real gates, both directions ----------------

    @Test
    @DisplayName("hypothesis: TENANT_ADMIN -> ADMIN at the org scope (manage own, refused foreign)")
    void tenantAdminMapping() {
        comparably(() -> assertThat(rest.withBasicAuth("ta-a", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", inviteeId.toString(), "workspace_role", "MEMBER"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED), "ta manages own org's workspace");
        comparably(() -> assertThat(rest.withBasicAuth("ta-a", "pw")
                .getForEntity(url("/admin/apps/" + wsZ + "/members"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND), "ta refused at foreign org (404 probe)");
    }

    @Test
    @DisplayName("hypothesis: VIEWER -> VIEWER at the org scope (sees own, never writes)")
    void viewerMapping() {
        comparably(() -> assertThat(rest.withBasicAuth("viewer-a", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK), "viewer sees own org's workspace");
        comparably(() -> assertThat(rest.withBasicAuth("viewer-a", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", inviteeId.toString(), "workspace_role", "MEMBER"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN), "viewer refused manage");
    }

    @Test
    @DisplayName("hypothesis: WORKSPACE_ADMIN -> ADMIN at the workspace scope (manages own, refused at sibling)")
    void workspaceAdminMapping() {
        comparably(() -> assertThat(rest.withBasicAuth("wsadmin-x", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", inviteeId.toString(), "workspace_role", "MEMBER"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED), "workspace admin manages own workspace");
        comparably(() -> assertThat(rest.withBasicAuth("wsadmin-x", "pw")
                .getForEntity(url("/admin/apps/" + wsZ + "/members"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND), "workspace admin refused at foreign workspace");
    }

    @Test
    @DisplayName("hypothesis: MEMBER -> DEVELOPER at the workspace scope (uses, never manages)")
    void memberMapping() {
        comparably(() -> assertThat(rest.withBasicAuth("member-x", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK), "member reads own workspace");
        comparably(() -> assertThat(rest.withBasicAuth("member-x", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", inviteeId.toString(), "workspace_role", "MEMBER"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN), "member refused manage (the leak vector)");
    }

    @Test
    @DisplayName("hypothesis: global ADMIN -> OWNER at the root (reaches org and workspace alike)")
    void globalAdminMapping() {
        comparably(() -> assertThat(rest.withBasicAuth("root-admin", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK), "global admin sees org A's workspace");
        comparably(() -> assertThat(rest.withBasicAuth("root-admin", "pw")
                .postForEntity(url("/admin/apps/" + wsZ + "/members"),
                        Map.of("account_id", accounts.save(new AdminAccount("invitee-b",
                                passwordEncoder.encode("pw"), Role.VIEWER, orgB)).getId().toString(),
                                "workspace_role", "MEMBER"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED), "global admin manages org B's workspace");
    }

    // -- the derivation-agreement pin ------------------------------------------------------

    @Test
    @DisplayName("the Java derivation equals the id V25 wrote for the same source row - the bridge cannot silently break")
    void derivationAgreesWithTheMigration() {
        UUID orgScopeJava = ShadowAuthz.deriveScopeId(TargetKind.ORG, orgA);
        UUID wsScopeJava = ShadowAuthz.deriveScopeId(TargetKind.WORKSPACE, wsX);
        assertThat(jdbc.queryForObject(
                "select count(*) from scopes where id = ? and kind = 'TENANT'", Integer.class, orgScopeJava))
                .as("SQL and Java compute the SAME org-scope id, or every comparison quietly "
                        + "reports not-comparable while the tallies look healthy")
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from scopes where id = ? and kind = 'GROUP'", Integer.class, wsScopeJava))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("and zero disagreements stands across everything this class drove")
    void zeroDisagreementsOverall() {
        assertThat(count("disagree"))
                .as("every hypothesis case above shares this context's counters")
                .isZero();
    }
}
