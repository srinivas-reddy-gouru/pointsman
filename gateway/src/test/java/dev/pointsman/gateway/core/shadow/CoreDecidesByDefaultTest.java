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
 * CORE-5's pin: with NO configuration of {@code pointsman.authz.core.decides} anywhere - no
 * properties attribute, nothing in the test profile - the NEW MODEL DECIDES. That is the
 * whole functional change of the slice, and this is what catches somebody later reverting
 * the default without meaning to: the mutation is one word in ShadowAuthz's @Value.
 *
 * <p>The proof cannot be "a request succeeded", because success is what BOTH models produce
 * for a legitimate caller. It has to be a case where the two models differ and the new one's
 * answer is the one served: a core-side revocation the old world knows nothing about.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CoreDecidesByDefaultTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MeterRegistry meters;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;
    UUID orgA;
    UUID taId;

    @BeforeEach
    void seed() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        jdbc.update("delete from scopes");
        accounts.deleteAll();
        orgs.deleteAll();
        String pw = passwordEncoder.encode("pw");
        orgA = orgs.save(new Organization("Default Org")).getId();
        taId = accounts.save(new AdminAccount("dflt-ta", pw, Role.TENANT_ADMIN, orgA)).getId();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    @Test
    @DisplayName("no flag configured anywhere: the NEW model decides - a core-side revocation the old world cannot see governs the response")
    void theNewModelDecidesWithoutAnyConfiguration() {
        // both models agree the tenant admin may read their own org
        assertThat(rest.withBasicAuth("dflt-ta", "pw")
                .getForEntity(url("/admin/organizations/" + orgA + "/apps"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        // revoke ONLY in the core; the old role check still admits this caller
        jdbc.update("update grants set revoked_at = now() where id = ?",
                Derivation.accountRoleGrantId(taId));

        double disagreeBefore = meters.counter("pointsman.shadow.authz.comparisons", "outcome", "disagree").count();
        assertThat(rest.withBasicAuth("dflt-ta", "pw")
                .getForEntity(url("/admin/organizations/" + orgA + "/apps"), String.class)
                .getStatusCode())
                .as("the new model's denial governs, with no flag set - the CORE-5 default")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(meters.counter("pointsman.shadow.authz.comparisons", "outcome", "disagree").count())
                .isEqualTo(disagreeBefore + 1);
    }
}
