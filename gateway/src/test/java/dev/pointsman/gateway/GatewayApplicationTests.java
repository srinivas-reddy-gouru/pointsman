package dev.pointsman.gateway;

import dev.pointsman.gateway.cache.CacheThresholds;
import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GatewayApplicationTests {

    @LocalServerPort
    int port;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    AdminAccountRepository adminAccounts;

    @Autowired
    org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    @BeforeEach
    void seedAdmin() {
        // /actuator/refresh, /actuator/env, and /internal/** are ADMIN-only since the hardening slice.
        if (!adminAccounts.existsByUsername("ops")) {
            adminAccounts.save(new AdminAccount("ops", passwordEncoder.encode("ops-pw"), Role.ADMIN));
        }
    }

    @Test
    void contextLoads() {
        // Spring context must start without errors
    }

    @Test
    void actuatorHealthReturns200() throws Exception {
        // MockMvc is fine here — we're just checking the route exists and responds
        mockMvc.perform(get("/actuator/health"))
               .andExpect(status().isOk());
    }

    @Test
    void actuatorRefreshEndpointIsExposedToAdminsOnly() {
        // Spring Cloud's POST /actuator/refresh must be reachable (the cache-threshold hot-reload flow)
        // — but only with admin credentials; unauthenticated it is 401 (env mutation surface).
        var unauthenticated = restTemplate.postForEntity(
                "http://localhost:" + port + "/actuator/refresh", null, String.class);
        assertThat(unauthenticated.getStatusCode().value()).isEqualTo(401);

        var asAdmin = restTemplate.withBasicAuth("ops", "ops-pw").postForEntity(
                "http://localhost:" + port + "/actuator/refresh", null, String.class);
        assertThat(asAdmin.getStatusCode().is2xxSuccessful()).isTrue();
    }

    @Autowired
    CacheThresholds cacheThresholds;

    @Autowired
    ConfigurableEnvironment environment;

    @Test
    void cacheThresholdRetunesFromLiveEnvironmentWithoutRestart() {
        // The wired CacheThresholds reads the live Environment — what POST /actuator/env mutates.
        assertThat(cacheThresholds.thresholdFor(Modality.TEXT)).isEqualTo(0.92);

        environment.getPropertySources().addFirst(new MapPropertySource("runtime-tune",
                Map.of("pointsman.cache.modalities.text.threshold", "0.97")));
        try {
            assertThat(cacheThresholds.thresholdFor(Modality.TEXT)).isEqualTo(0.97); // picked up live
        } finally {
            environment.getPropertySources().remove("runtime-tune");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void threadInfoEndpointShowsVirtualThread() {
        // Must use a real HTTP call so the request is handled by a Tomcat virtual thread,
        // not the MockMvc test thread (which is always a platform thread).
        var response = restTemplate.withBasicAuth("ops", "ops-pw").getForObject(
                "http://localhost:" + port + "/internal/thread-info", Map.class);

        assertThat(response).isNotNull();
        assertThat(response.get("isVirtual")).isEqualTo(true);
    }
}
