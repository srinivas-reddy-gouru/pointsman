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
 * CORE-4 closing commit, flag-on: the six surveyed handlers are governed by the new model.
 * One tenant-facing view (ops spend) and one operator surface (guardrail health) stand in
 * for their groups, plus the pin that makes migration-plan.md's EXPECTED FLIP DISAGREEMENT
 * executable: an org-less non-ADMIN account - which reads cross-tenant today because the
 * resolved scope is null and the query goes unfiltered - is DENIED under the flip (the null
 * scope targets the ROOT with an ADMIN floor, and the principal holds no root grant). That
 * denial is the design working; this test is why CORE-5 will read the disagreement
 * correctly instead of hunting a bug.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.authz.core.decides=true")
@ActiveProfiles("test")
class OpsEndpointFlipTest {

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
        orgA = orgs.save(new Organization("Ops Org")).getId();
        operatorId = accounts.save(new AdminAccount("ops-root", pw, Role.ADMIN)).getId();
        taId = accounts.save(new AdminAccount("ops-ta", pw, Role.TENANT_ADMIN, orgA)).getId();
        accounts.save(new AdminAccount("ops-orgless", pw, Role.VIEWER));   // the documented shape
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private double comparisons(String outcome) {
        return meters.counter("pointsman.shadow.authz.comparisons", "outcome", outcome).count();
    }

    @Test
    @DisplayName("tenant-facing view governed: the TA reads their own spend, and a core-revoked grant flips it to 403")
    void tenantFacingViewGoverned() {
        double agreeBefore = comparisons("agree");
        assertThat(rest.withBasicAuth("ops-ta", "pw")
                .getForEntity(url("/admin/ops/spend"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(comparisons("agree")).isGreaterThanOrEqualTo(agreeBefore + 1);

        jdbc.update("update grants set revoked_at = now() where id = ?",
                Derivation.accountRoleGrantId(taId));
        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("ops-ta", "pw")
                .getForEntity(url("/admin/ops/spend"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore + 1);
    }

    @Test
    @DisplayName("operator surface governed: health agrees both directions, and a root downgrade below ADMIN flips it")
    void operatorSurfaceGoverned() {
        double agreeBefore = comparisons("agree");
        assertThat(rest.withBasicAuth("ops-root", "pw")
                .getForEntity(url("/admin/ops/guardrails/health"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.withBasicAuth("ops-ta", "pw")
                .getForEntity(url("/admin/ops/guardrails/health"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(comparisons("agree")).isGreaterThanOrEqualTo(agreeBefore + 2);

        jdbc.update("update grants set role = 'VIEWER' where id = ?",
                Derivation.accountRoleGrantId(operatorId));
        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("ops-root", "pw")
                .getForEntity(url("/admin/ops/guardrails/health"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore + 1);
    }

    @Test
    @DisplayName("THE EXPECTED FLIP DISAGREEMENT (migration-plan.md): the org-less viewer's cross-tenant read is denied, as designed")
    void orglessAccountDeniedUnderFlip() {
        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("ops-orgless", "pw")
                .getForEntity(url("/admin/ops/spend"), String.class).getStatusCode())
                .as("null resolved scope targets the ROOT with an ADMIN floor; no grant reaches it")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(comparisons("disagree"))
                .as("a DISAGREEMENT, not a fallback: the principal exists, it simply holds no root grant")
                .isEqualTo(disagreeBefore + 1);
    }
}
