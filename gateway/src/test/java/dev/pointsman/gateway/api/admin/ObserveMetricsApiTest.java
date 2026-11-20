package dev.pointsman.gateway.api.admin;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * P4b — {@code /admin/observe/metrics/overview}: the ADMIN-only shaped Prometheus proxy.
 *
 * <p>The two ruled properties, each with its mutation:
 * <ul>
 *   <li><b>ADMIN-only-global</b> (no metric carries a tenant label, by CardinalityGate design —
 *       a non-ADMIN reading global series would leak cross-tenant traffic patterns): TENANT_ADMIN
 *       and VIEWER → 403. Mutation M-METRICS-OPEN: widen the gate to TENANT_ADMIN → red.</li>
 *   <li><b>Honest degradation</b>: Prometheus absent → HTTP 200 {@code available:false} with a
 *       reason — never a 500. Mutation M-DEGRADE-500: rethrow instead of catching → red.</li>
 * </ul>
 * Plus: the proxy SHAPES (clean {t,v} points and named scalars — no PromQL envelope leakage).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=observe-metrics")
@ActiveProfiles("test")
class ObserveMetricsApiTest {

    @RegisterExtension
    static WireMockExtension prom = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.observability.prometheus.url", prom::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        AdminAccount ta = new AdminAccount("ta", passwordEncoder.encode("pw"), Role.TENANT_ADMIN);
        ta.setOrgId(UUID.randomUUID());
        users.save(ta);

        prom.resetAll();
        // range queries → one series with two samples (the second is NaN → must be dropped)
        prom.stubFor(get(urlPathEqualTo("/api/v1/query_range")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"status":"success","data":{"resultType":"matrix","result":[
                          {"metric":{},"values":[[1760000000,"12.5"],[1760000060,"NaN"]]}]}}""")));
        // instant queries → a single scalar-ish vector
        prom.stubFor(get(urlPathEqualTo("/api/v1/query")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"status":"success","data":{"resultType":"vector","result":[
                          {"metric":{"model":"gpt-4o","__name__":"x"},"value":[1760000000,"7"]}]}}""")));
    }

    private String url() {
        return "http://localhost:" + port + "/admin/observe/metrics/overview";
    }

    @Test
    @DisplayName("ADMIN-only (RULED): TENANT_ADMIN gets 403 — unlabeled global series are the operator's, not a tenant's")
    void nonAdminIsForbidden() {
        assertThat(rest.withBasicAuth("ta", "pw").getForEntity(url(), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rest.withBasicAuth("admin", "pw").getForEntity(url(), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the proxy SHAPES: clean {t,v} points + named scalars, NaN dropped, no PromQL envelope leakage")
    void shapesCleanJson() {
        ResponseEntity<Map> res = rest.withBasicAuth("admin", "pw").getForEntity(url(), Map.class);
        Map<String, Object> body = res.getBody();
        assertThat(body.get("available")).as("reason: %s", body.get("reason")).isEqualTo(true);

        List<Map<String, Object>> ratePoints = (List<Map<String, Object>>) body.get("request_rate_per_min");
        assertThat(ratePoints).as("NaN sample dropped").hasSize(1);
        assertThat(ratePoints.get(0).keySet()).containsExactlyInAnyOrder("t", "v");

        Map<String, Object> cache = (Map<String, Object>) body.get("cache");
        assertThat(cache.get("hits")).isEqualTo(7);   // shaped scalar, not a vector envelope
        // no PromQL envelope leakage anywhere in the response
        assertThat(res.toString()).doesNotContain("resultType").doesNotContain("__name__");
    }

    @Test
    @DisplayName("honest degradation: Prometheus absent → 200 available:false with the reason — NEVER a 500")
    void degradesToStructuredUnavailable() {
        prom.resetAll();   // every query now 404s → the client maps to unavailable
        prom.stubFor(get(urlPathEqualTo("/api/v1/query_range")).willReturn(aResponse().withStatus(404)));

        ResponseEntity<Map> res = rest.withBasicAuth("admin", "pw").getForEntity(url(), Map.class);
        assertThat(res.getStatusCode()).as("degradation is a designed state").isEqualTo(HttpStatus.OK);
        assertThat(res.getBody().get("available")).isEqualTo(false);
        assertThat((String) res.getBody().get("reason")).isNotBlank();
    }
}
