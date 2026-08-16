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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-4 group two, flag-on: the new model governs the CONVERTED org-addressed endpoints
 * (shape two - target in the path, ORG scope, forbidden refusal). Same construction as the
 * other flip tests: agreement in both directions first, then a core-side divergence that
 * changes the HTTP status, proving the ORG target derivation is the deciding input.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.authz.core.decides=true")
@ActiveProfiles("test")
class OrgScopedEndpointFlipTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MeterRegistry meters;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;
    UUID orgA;
    UUID orgB;
    UUID viewerId;

    @BeforeEach
    void seed() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        jdbc.update("delete from scopes");
        accounts.deleteAll();
        orgs.deleteAll();
        String pw = passwordEncoder.encode("pw");
        orgA = orgs.save(new Organization("Org2 A")).getId();
        orgB = orgs.save(new Organization("Org2 B")).getId();
        viewerId = accounts.save(new AdminAccount("org2-viewer", pw, Role.VIEWER, orgA)).getId();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private double comparisons(String outcome) {
        return meters.counter("pointsman.shadow.authz.comparisons", "outcome", outcome).count();
    }

    @Test
    @DisplayName("org-addressed conversion agrees in both directions: own org admitted, foreign org forbidden")
    void orgTargetComparesAndAgrees() {
        double agreeBefore = comparisons("agree");
        double disagreeBefore = comparisons("disagree");

        assertThat(rest.withBasicAuth("org2-viewer", "pw")
                .getForEntity(url("/admin/organizations/" + orgA + "/apps"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.withBasicAuth("org2-viewer", "pw")
                .getForEntity(url("/admin/organizations/" + orgB + "/apps"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(comparisons("agree")).isGreaterThanOrEqualTo(agreeBefore + 2);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore);
    }

    @Test
    @DisplayName("core grant revoked under a standing old role: the new model's denial governs the org-addressed response")
    void newModelDenialGovernsOrgTarget() {
        jdbc.update("update grants set revoked_at = now() where id = ?",
                Derivation.accountRoleGrantId(viewerId));

        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("org2-viewer", "pw")
                .getForEntity(url("/admin/organizations/" + orgA + "/apps"), String.class).getStatusCode())
                .as("old world still admits the own-org viewer; the revoked core grant decides")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore + 1);
    }
}
