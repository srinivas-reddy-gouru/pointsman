package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.identity.KeyKind;

import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.identity.User;
import dev.pointsman.gateway.identity.UserRepository;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-4 group three, flag-on: the LOADED-target rows are governed by the new model.
 * Three pins beyond the by-now-standard divergence shape:
 *
 * <ul>
 *   <li><b>The layered refusal survives the flip:</b> a VIEWER on a key write still gets the
 *       pre-filter's 403 (never a 404 oracle), and a divergence against an old-admitted
 *       TENANT_ADMIN refuses with the probe guard's 404 - refusal codes never change.</li>
 *   <li><b>The null-org degradation is COMPARABLE:</b> a standalone key (owning org null)
 *       targets the PLATFORM ROOT with an ADMIN floor, and both directions agree - the
 *       operator acts, the tenant admin sees the same 404 as ever. The mutation partner
 *       drops the degradation, which turns these flows into fallbacks and reddens the
 *       agree-advance assertions.</li>
 *   <li><b>The user-tier org-direct branch is on the seam:</b> a core-revoked grant flips a
 *       legitimate user-limits write into a 403, one counted disagreement.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.authz.core.decides=true")
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class ShapeThreeFlipTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MeterRegistry meters;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;
    UUID orgA;
    UUID taId;
    UUID orgKeyId;
    UUID strayKeyId;
    UUID orgUserId;

    @BeforeEach
    void seed() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        jdbc.update("delete from scopes");
        apiKeys.deleteAll();
        users.deleteAll();
        accounts.deleteAll();
        orgs.deleteAll();
        String pw = passwordEncoder.encode("pw");
        orgA = orgs.save(new Organization("S3 Org")).getId();
        accounts.save(new AdminAccount("s3-root", pw, Role.ADMIN));
        taId = accounts.save(new AdminAccount("s3-ta", pw, Role.TENANT_ADMIN, orgA)).getId();
        accounts.save(new AdminAccount("s3-viewer", pw, Role.VIEWER, orgA));

        ApiKey orgKey = new ApiKey("s3-hash-org", "pointsman-org", KeyKind.SERVICE, null);
        orgKey.setOrgId(orgA);
        orgKeyId = apiKeys.save(orgKey).getId();
        strayKeyId = apiKeys.save(new ApiKey("s3-hash-stray", "pointsman-stray", KeyKind.SERVICE, null)).getId();   // org null

        User orgUser = new User("s3-user@example.com", orgA, null);
        orgUserId = users.save(orgUser).getId();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private double comparisons(String outcome) {
        return meters.counter("pointsman.shadow.authz.comparisons", "outcome", outcome).count();
    }

    private double fallbacks(String gate, String reason) {
        return meters.counter("pointsman.authz.core.fallback", "gate", gate, "reason", reason).count();
    }

    @Test
    @DisplayName("key writes: both refusal layers keep their codes under the flip, and agreement holds in every direction")
    void layeredRefusalSurvivesTheFlip() {
        double agreeBefore = comparisons("agree");
        double disagreeBefore = comparisons("disagree");

        // the VIEWER still hits the pre-filter's 403 - never a 404 oracle
        assertThat(rest.withBasicAuth("s3-viewer", "pw")
                .exchange(url("/admin/keys/" + orgKeyId), HttpMethod.DELETE, null, String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // the TENANT_ADMIN's legitimate revoke stands
        assertThat(rest.withBasicAuth("s3-ta", "pw")
                .exchange(url("/admin/keys/" + orgKeyId), HttpMethod.DELETE, null, String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(comparisons("agree")).isGreaterThanOrEqualTo(agreeBefore + 2);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore);
    }

    @Test
    @DisplayName("core grant revoked under a standing old role: the key write refuses with the probe guard's 404, one counted disagreement")
    void newModelDenialRefusesWithProbeGuard() {
        jdbc.update("update grants set revoked_at = now() where id = ?",
                Derivation.accountRoleGrantId(taId));

        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("s3-ta", "pw")
                .exchange(url("/admin/keys/" + orgKeyId), HttpMethod.DELETE, null, String.class)
                .getStatusCode())
                .as("old admits the TA, so the refusal keeps the probe guard's code")
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore + 1);
    }

    @Test
    @DisplayName("a standalone key (org null) degrades to the root with an ADMIN floor - and the degraded flows are COMPARABLE, not fallbacks")
    void nullOrgDegradationIsComparable() {
        double agreeBefore = comparisons("agree");
        double fallbackBefore = fallbacks("admin.keys.read", "not_comparable");

        // the operator reads it (OWNER at the root satisfies the ADMIN floor)
        assertThat(rest.withBasicAuth("s3-root", "pw")
                .getForEntity(url("/admin/keys/" + strayKeyId + "/effective-limits"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        // the tenant admin sees the same 404 as ever (equals(null) was false; no root grant now)
        assertThat(rest.withBasicAuth("s3-ta", "pw")
                .getForEntity(url("/admin/keys/" + strayKeyId + "/effective-limits"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(comparisons("agree"))
                .as("the degraded target produced real comparisons in both directions")
                .isGreaterThanOrEqualTo(agreeBefore + 2);
        assertThat(fallbacks("admin.keys.read", "not_comparable"))
                .as("degradation means COMPARABLE, never a fallback")
                .isEqualTo(fallbackBefore);
    }

    @Test
    @DisplayName("user-tier org-direct gates are on the seam: a core-revoked grant makes the user invisible (the probe guard's 404)")
    void orgDirectUserManageGoverned() {
        assertThat(rest.withBasicAuth("s3-ta", "pw")
                .exchange(url("/admin/users/" + orgUserId + "/limits"), HttpMethod.PUT,
                        new org.springframework.http.HttpEntity<>(Map.of("rpm_limit", 5),
                                jsonHeaders()),
                        String.class).getStatusCode()).isEqualTo(HttpStatus.OK);

        jdbc.update("update grants set revoked_at = now() where id = ?",
                Derivation.accountRoleGrantId(taId));

        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("s3-ta", "pw")
                .exchange(url("/admin/users/" + orgUserId + "/limits"), HttpMethod.PUT,
                        new org.springframework.http.HttpEntity<>(Map.of("rpm_limit", 6),
                                jsonHeaders()),
                        String.class).getStatusCode())
                .as("the VISIBILITY gate denies first under the flip, and its refusal is the "
                        + "probe guard's 404 - a caller the new model says cannot see the user "
                        + "learns nothing from the status")
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(comparisons("disagree")).isGreaterThanOrEqualTo(disagreeBefore + 1);
    }

    private static org.springframework.http.HttpHeaders jsonHeaders() {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return headers;
    }
}
