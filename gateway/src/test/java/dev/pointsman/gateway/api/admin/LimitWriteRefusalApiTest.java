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
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The write-time half of the lying-control fix, pinned with the REAL guard: on a deployment
 * whose counter store is disabled (this profile), a limit write is REFUSED naming the setting -
 * never stored as a number nothing enforces. Deliberately NOT importing
 * {@code CounterStorePresentConfig}: this class is the one place the guard must be itself.
 *
 * <p>Also pins what stays LEGAL while the store is off, because a refusal that blocks
 * remediation would be as wrong as the silence it replaces: an all-null (clearing) write, and
 * entity creation that configures no limits.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=limit-write-refusal")
@ActiveProfiles("test")
class LimitWriteRefusalApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;

    private UUID orgId;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        ResponseEntity<Map> created = exchange(HttpMethod.POST, "/admin/organizations",
                Map.of("name", "Refusal Org " + UUID.randomUUID()));
        assertThat(created.getStatusCode().is2xxSuccessful()).as("org create: " + created).isTrue();
        orgId = UUID.fromString(String.valueOf(created.getBody().get("id")));
    }

    @Test
    @DisplayName("M-GUARD-SKIPS pin: a rule write while the store is disabled is refused naming pointsman.redis.enabled")
    void ruleWriteRefusesNamingTheSetting() {
        ResponseEntity<Map> resp = exchange(HttpMethod.POST,
                "/admin/organizations/" + orgId + "/rules",
                Map.of("count_by", java.util.List.of("principal"),
                        "amount", "cost", "budget", 100,
                        "window", Map.of("kind", "calendar", "count", 1, "unit", "month",
                                "anchor_zone", "UTC", "anchor_reset_time", "00:00", "anchor_day", 1),
                        "action", "block"));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        String message = String.valueOf(resp.getBody());
        assertThat(message).contains("pointsman.redis.enabled");
        assertThat(message).contains("nothing can enforce");
    }

    @Test
    @DisplayName("a limits PUT that configures a value is refused; the surface never shows a number nothing enforces")
    void limitsPutWithValuesRefuses() {
        ResponseEntity<Map> resp = exchange(HttpMethod.PUT,
                "/admin/organizations/" + orgId + "/limits", Map.of("max_budget", 100));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(resp.getBody())).contains("pointsman.redis.enabled");
    }

    @Test
    @DisplayName("clearing stays legal: an all-null limits PUT is how an operator remedies, not a lie to store")
    void clearingWriteIsAllowed() {
        ResponseEntity<Map> resp = exchange(HttpMethod.PUT,
                "/admin/organizations/" + orgId + "/limits", Map.of());
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("creation without limits stays legal: the guard refuses configured numbers, not entities")
    void creationWithoutLimitsIsAllowed() {
        ResponseEntity<Map> resp = exchange(HttpMethod.POST, "/admin/organizations",
                Map.of("name", "Plain Org " + UUID.randomUUID()));
        assertThat(resp.getStatusCode().is2xxSuccessful()).as("plain create: " + resp).isTrue();
    }

    private ResponseEntity<Map> exchange(HttpMethod method, String path, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth("admin", "pw").exchange(
                "http://localhost:" + port + path, method, new HttpEntity<>(body, headers), Map.class);
    }
}
