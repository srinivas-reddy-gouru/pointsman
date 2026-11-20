package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-4 group one, flag-on: the new model governs the CONVERTED operator endpoints. The
 * representative flows follow CoreFlipDecisionTest's shape - divergence is constructed in
 * the core tables and observed at the HTTP status level - plus the pin the two-floor ruling
 * deserves: the SAME actor, downgraded in core from OWNER to ADMIN at the root, is still
 * admitted by the ADMIN-floor endpoints and now REFUSED by the OWNER-floor ones
 * (createUser), while the old world would admit both. That downgrade is exactly the
 * post-migration world where the createUser/updateUser floor choice becomes observable,
 * proven here before it can matter in production.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.authz.core.decides=true")
@ActiveProfiles("test")
class OperatorEndpointFlipTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MeterRegistry meters;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;
    UUID operatorId;

    @BeforeEach
    void seed() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        jdbc.update("delete from scopes");
        accounts.deleteAll();
        orgs.deleteAll();
        String pw = passwordEncoder.encode("pw");
        operatorId = accounts.save(new AdminAccount("op-root", pw, Role.ADMIN)).getId();
        // a REAL org, so the viewer projects fully and their denial is a comparable agreement,
        // never a not-comparable fallback (a random org id would be the V25-unprojectable shape)
        UUID orgId = orgs.save(new Organization("Op Org")).getId();
        accounts.save(new AdminAccount("op-viewer", pw, Role.VIEWER, orgId));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private double comparisons(String outcome) {
        return meters.counter("pointsman.shadow.authz.comparisons", "outcome", outcome).count();
    }

    @Test
    @DisplayName("converted operator endpoints are governed by the new model and agree in both directions")
    void convertedEndpointsCompareAndAgree() {
        double agreeBefore = comparisons("agree");
        double disagreeBefore = comparisons("disagree");

        // allow direction: the operator (OWNER at the root via dual-write) reads the registry
        assertThat(rest.withBasicAuth("op-root", "pw")
                .getForEntity(url("/admin/registry/models"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // deny direction: a non-operator hits the same converted endpoint (no grant on the root path)
        assertThat(rest.withBasicAuth("op-viewer", "pw")
                .getForEntity(url("/admin/registry/models"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(comparisons("agree")).isGreaterThanOrEqualTo(agreeBefore + 2);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore);
    }

    @Test
    @DisplayName("the two-floor ruling bites: a root ADMIN (downgraded from OWNER in core) keeps ADMIN-floor endpoints and loses OWNER-floor ones")
    void ownerFloorDiffersFromAdminFloor() {
        // the post-migration shape: same principal, root grant downgraded OWNER -> ADMIN
        jdbc.update("update grants set role = 'ADMIN' where id = ?",
                Derivation.accountRoleGrantId(operatorId));

        double disagreeBefore = comparisons("disagree");

        // ADMIN floor (listUsers): old allows, new allows - agreement, 200
        assertThat(rest.withBasicAuth("op-root", "pw")
                .getForEntity(url("/admin/users"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore);

        // OWNER floor (createUser): old allows, new REFUSES - the new model governs, 403
        assertThat(rest.withBasicAuth("op-root", "pw")
                .postForEntity(url("/admin/users"),
                        Map.of("username", "flip-newbie", "password", "pw12345678", "role", "VIEWER"),
                        String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore + 1);
    }
}
