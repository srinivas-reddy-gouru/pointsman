package dev.pointsman.gateway.config;

import dev.pointsman.gateway.cache.CacheThresholds;
import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The operational-surface authorization matrix (the pre-deployment blocker): the mutating actuator
 * endpoints ({@code refresh}, writable {@code env}) and everything under {@code /internal/**} are
 * <b>ADMIN-only</b> over HTTP Basic, while health stays minimal and public and
 * Prometheus uses a separate read-only bearer token. Also proves the runtime cache-threshold retune flow
 * still works <em>authenticated</em>: {@code POST /actuator/env} with admin credentials really mutates
 * the live {@link CacheThresholds} read path.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.endpoints.web.exposure.include=health,info,prometheus,metrics,refresh,env",
        "management.endpoint.env.post.enabled=true",
        "pointsman.auth.metrics-token=Fixture-metrics-only-token-1234567890"})
@ActiveProfiles("test")
// Boot's test customizer sets management.defaults.metrics.export.enabled=false in EVERY test context;
// this restores the exporters so /actuator/prometheus exists here the way it does in a production boot,
// making the "scrape endpoint requires its scoped token" assertion real rather than vacuously testing a 404.
@AutoConfigureObservability
class ActuatorAndInternalSecurityTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminAccountRepository adminAccounts;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Autowired
    CacheThresholds cacheThresholds;

    @BeforeEach
    void seedAdmin() {
        if (!adminAccounts.existsByUsername("ops")) {
            adminAccounts.save(new AdminAccount("ops", passwordEncoder.encode("ops-pw"), Role.ADMIN));
        }
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private TestRestTemplate asAdmin() {
        return rest.withBasicAuth("ops", "ops-pw");
    }

    @Test
    void mutatingActuatorAndInternalEndpointsRequireAdmin() {
        // Unauthenticated → 401 on every restricted path (GET and the mutating POSTs alike).
        assertThat(rest.getForEntity(url("/actuator/env"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.postForEntity(url("/actuator/env"), envBody("pointsman.x", "1"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.postForEntity(url("/actuator/refresh"), null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.getForEntity(url("/internal/thread-info"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.exchange(url("/internal/cache"), org.springframework.http.HttpMethod.DELETE,
                null, String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void healthIsMinimalAndMetricsRequireTheirOwnCredential() {
        var health = rest.getForEntity(url("/actuator/health"), String.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody()).doesNotContain("components");
        assertThat(rest.getForEntity(url("/actuator/prometheus"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.getForEntity(url("/actuator/info"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        var h = new HttpHeaders(); h.setBearerAuth("Fixture-metrics-only-token-1234567890");
        assertThat(rest.exchange(url("/actuator/prometheus"), HttpMethod.GET,
                new HttpEntity<>(h), String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (String p : java.util.List.of("/admin/users", "/actuator/env", "/v1/models"))
            assertThat(rest.exchange(url(p), HttpMethod.GET, new HttpEntity<>(h), String.class).getStatusCode())
                    .as("metrics token must not grant access to " + p).isEqualTo(HttpStatus.UNAUTHORIZED);
        h.setBearerAuth("wrong");
        assertThat(rest.exchange(url("/actuator/prometheus"), HttpMethod.GET,
                new HttpEntity<>(h), String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void adminCanStillRetuneTheCacheThresholdAtRuntime() {
        // The flow the open endpoint existed for, now authenticated: POST /actuator/env mutates the
        // live Environment, and CacheThresholds reads it on the next lookup — no restart.
        assertThat(cacheThresholds.thresholdFor(Modality.TEXT)).isEqualTo(0.92);

        var response = asAdmin().postForEntity(url("/actuator/env"),
                envBody("pointsman.cache.modalities.text.threshold", "0.97"), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        try {
            assertThat(cacheThresholds.thresholdFor(Modality.TEXT)).isEqualTo(0.97);   // live retune
        } finally {
            // Restore so other tests in this (cached) context see the bound default again.
            asAdmin().postForEntity(url("/actuator/env"),
                    envBody("pointsman.cache.modalities.text.threshold", "0.92"), String.class);
        }

        // /internal is likewise usable WITH credentials (the diagnostics endpoint responds).
        assertThat(asAdmin().getForEntity(url("/internal/thread-info"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings("unchecked")
    void unknownPathsAre404NotFoundNot502ProviderError() {
        // Route-scanning bots and typo'd URLs must not count as provider errors in the alerting signal.
        // (/v1/** is permitAll, so the request reaches routing and misses — the pre-fix behavior was a
        // 502 provider_error from the catch-all swallowing NoResourceFoundException.)
        var resp = rest.getForEntity(url("/v1/definitely-not-a-real-endpoint"), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Map<String, Object> error = (Map<String, Object>) resp.getBody().get("error");
        assertThat(error.get("type")).isEqualTo("not_found_error");
        assertThat(error.get("type")).isNotEqualTo("provider_error");
    }

    private static HttpEntity<Map<String, String>> envBody(String name, String value) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(Map.of("name", name, "value", value), headers);
    }
}
