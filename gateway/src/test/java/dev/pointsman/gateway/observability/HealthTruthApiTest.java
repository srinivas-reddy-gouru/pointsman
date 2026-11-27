package dev.pointsman.gateway.observability;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.health.HealthEndpointProperties;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The load-bearing rule, pinned: liveness and readiness answer different questions and must not
 * share a check.
 *
 * <p><b>M-LIVENESS-DEPENDS</b>: liveness contains the process's own state and NOTHING else - no
 * db, no store, no downstream anything. The mutation adds a dependency to the liveness group;
 * the membership pin reddens. This is the rule that stops a database blip from restarting every
 * instance simultaneously.
 *
 * <p><b>M-READY-EARLY</b>: readiness follows the application's availability state, which Spring
 * flips to ACCEPTING_TRAFFIC only after every startup bean (migrations, snapshots, embedder
 * load) has finished. The pin drives the state machine both ways through the real endpoint; the
 * mutation drops readinessState from the group and the REFUSING half reddens - an instance that
 * reports ready while startup work is unfinished.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=health-truth")
@ActiveProfiles("test")
class HealthTruthApiTest {

    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwords;
    @BeforeEach void seedObserver() {
        if (!accounts.existsByUsername("health-observer"))
            accounts.save(new AdminAccount("health-observer", passwords.encode("Fixture-health-password"), Role.ADMIN));
    }
    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired ApplicationContext context;
    @Autowired HealthEndpointProperties healthProperties;
    @Autowired ApplicationAvailability availability;

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    @Test
    @DisplayName("M-LIVENESS-DEPENDS pin: the liveness group contains the process state and no dependency")
    void livenessGroupHasNoDependencies() {
        assertThat(healthProperties.getGroup().get("liveness").getInclude())
                .containsExactly("livenessState");
    }

    @Test
    @DisplayName("readiness includes what makes serving impossible - and NOT the counter store, whose death serves degraded")
    void readinessGroupIncludesServingDependencies() {
        // Corrected ruling (launch-board slice): a dead store leaves serving possible (rate fails
        // open, budget enforces via the ledger), so it announces DEGRADED and never unreadies.
        assertThat(healthProperties.getGroup().get("readiness").getInclude())
                .containsExactlyInAnyOrder("readinessState", "db");
    }

    @Test
    @DisplayName("liveness stays true while readiness is false: the two answers are independent end to end")
    void livenessStaysTrueWhileUnready() {
        assertThat(rest.getForEntity(url("/actuator/health/liveness"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.getForEntity(url("/actuator/health/readiness"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
        try {
            // M-READY-EARLY pin: while the application state says traffic must not come, readiness
            // says so over HTTP - and liveness is UNTOUCHED by it.
            assertThat(rest.getForEntity(url("/actuator/health/readiness"), Map.class).getStatusCode())
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(rest.getForEntity(url("/actuator/health/liveness"), Map.class).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        } finally {
            AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
        }
        assertThat(rest.getForEntity(url("/actuator/health/readiness"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(availability.getReadinessState()).isEqualTo(ReadinessState.ACCEPTING_TRAFFIC);
    }

    @Test
    @DisplayName("a degradation that still serves is visible without unreadiness: policy service down reads DEGRADED at HTTP 200")
    void policyDegradationIsVisibleButNotUnready() {
        // The test profile has no policy service: the indicator must say DEGRADED (never UP -
        // a component that is down must not read as up) while readiness stays 200.
        ResponseEntity<Map> aggregate = rest.withBasicAuth("health-observer", "Fixture-health-password").getForEntity(url("/actuator/health"), Map.class);
        assertThat(aggregate.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> components = (Map<String, Object>) aggregate.getBody().get("components");
        Map<String, Object> policy = (Map<String, Object>) components.get("policyService");
        assertThat(policy).as("the policy indicator exists on the aggregate").isNotNull();
        assertThat(policy.get("status")).isEqualTo("DEGRADED");

        assertThat(rest.getForEntity(url("/actuator/health/readiness"), Map.class).getStatusCode())
                .as("every instance is equally degraded - unreadiness would remove capacity for no gain")
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the disabled counter store reads UP-with-enabled=false on the aggregate, not DOWN: configured-away is not dead")
    void disabledStoreIsNotDown() {
        ResponseEntity<Map> readiness = rest.withBasicAuth("health-observer", "Fixture-health-password").getForEntity(url("/actuator/health"), Map.class);
        assertThat(readiness.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> components = (Map<String, Object>) readiness.getBody().get("components");
        Map<String, Object> store = (Map<String, Object>) components.get("counterStore");
        assertThat(store).isNotNull();
        assertThat(store.get("status")).isEqualTo("UP");
        assertThat(((Map<String, Object>) store.get("details")).get("enabled")).isEqualTo(false);
    }
}
