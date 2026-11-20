package dev.pointsman.gateway.security;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 2a security guard — admin-route authz (review §G-6: CVE-2026-35029 {@code /config/update} had no
 * admin authz → RCE). A data-plane bearer (an API key, or any non-admin token) must NEVER reach an admin
 * registry-mutation route — the control/data-plane split (enforced structurally by {@code PlaneBoundaryTest})
 * proven at runtime.
 *
 * <p><b>Sink-mutation (reintroduce the hole → red):</b> relax the {@code /admin/**} matcher in
 * {@code SecurityConfig} to {@code permitAll()} and this reddens (the route starts answering 2xx).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Tag("security-guard")
class AdminAuthzGuardTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    private ResponseEntity<String> getWithBearer(String path, String bearer) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(bearer);
        return rest.exchange("http://localhost:" + port + path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    @Test
    void aDataPlaneBearerCannotReachAnAdminRegistryRoute() {
        ResponseEntity<String> r =
                getWithBearer("/admin/registry/models", "sk-pointsman-deadbeefdeadbeefdeadbeefdeadbeef");
        assertThat(r.getStatusCode().is2xxSuccessful())
                .as("G-6: a data-plane bearer must NOT reach /admin/registry/models (was %s)", r.getStatusCode())
                .isFalse();
        assertThat(r.getStatusCode().value())
                .as("denied as unauthorized/forbidden, never a 2xx or a 5xx stacktrace")
                .isIn(401, 403);
    }
}
