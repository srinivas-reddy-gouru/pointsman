package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P6b — the belief view with bandit routing SWITCHED OFF. {@link
 * dev.pointsman.gateway.routing.bandit.BanditParametersRegistry} is
 * {@code @ConditionalOnProperty("pointsman.bandit.enabled")}, so the bean is simply absent here.
 *
 * <p><b>M-BANDIT-DISABLED-IS-ITS-OWN-STATE</b> — the endpoint must stay reachable and report
 * {@code enabled: false}, NOT 500 on a missing bean and NOT masquerade as "not yet fetched" (which
 * would tell an operator to go wait for a poll that is never coming). Mutation: inject the registry
 * as a hard dependency → the context fails to start with bandit off → red (that is exactly how this
 * pin was discovered).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"pointsman.test.context-fork=bandit-state-off", "pointsman.bandit.enabled=false"})
@ActiveProfiles("test")
class BanditStateDisabledApiTest {

    @LocalServerPort int port;

    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"),
                Role.TENANT_ADMIN, UUID.randomUUID()));
    }

    @Test
    @DisplayName("M-BANDIT-DISABLED-IS-ITS-OWN-STATE: bandit off ⇒ enabled:false, a live 200, not a 500 and not 'not fetched'")
    void banditOffIsItsOwnHonestState() {
        ResponseEntity<Map<String, Object>> r = rest.withBasicAuth("tenantA", "pw")
                .exchange("http://localhost:" + port + "/admin/bandit/state", HttpMethod.GET, null,
                        new ParameterizedTypeReference<Map<String, Object>>() { });

        assertThat(r.getStatusCode()).as("the missing bean must not 500 the surface").isEqualTo(HttpStatus.OK);
        Map<String, Object> body = r.getBody();
        assertThat(body.get("enabled")).as("the feature is OFF — a distinct truth").isEqualTo(false);
        assertThat(body.get("fetched")).isEqualTo(false);
        assertThat((List<?>) body.get("workloads")).isEmpty();
        assertThat(body.get("version")).isNull();
        assertThat(((Number) body.get("lints_key_count")).longValue()).isZero();
    }
}
