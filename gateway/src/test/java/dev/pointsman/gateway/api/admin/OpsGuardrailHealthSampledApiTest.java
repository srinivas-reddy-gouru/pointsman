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
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * UX-1 (M-EXACT's target) — the conditional-exactness flag flips with the CONFIGURED rate: at
 * {@code audit-sample-rate=0.25} the activity counts are estimates and the wire says so
 * ({@code exact:false}), so the FE footer's "exact" wording can never render against sampled
 * data. Degradation counts stay exact regardless (recordAlways is sampling-exempt) — the two
 * claims are different and the response separates them. Mutation: hardcode {@code exact:true}
 * → this pin goes red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=ops-guardrail-health-sampled",
        "pointsman.guardrails.audit-sample-rate=0.25",
})
@ActiveProfiles("test")
class OpsGuardrailHealthSampledApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
    }

    @Test
    @DisplayName("M-EXACT: at a sampled rate the wire says exact:false and names the rate")
    void sampledRateFlipsTheExactnessFlag() {
        ResponseEntity<Map<String, Object>> res = rest.withBasicAuth("admin", "pw").exchange(
                "http://localhost:" + port + "/admin/ops/guardrails/health?hours=24",
                HttpMethod.GET, null, new ParameterizedTypeReference<Map<String, Object>>() { });
        assertThat(((Number) res.getBody().get("audit_sample_rate")).doubleValue()).isEqualTo(0.25);
        assertThat(res.getBody().get("exact"))
                .as("sampled activity counts must never wear the 'exact' label").isEqualTo(false);
    }
}
