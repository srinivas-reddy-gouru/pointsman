package dev.pointsman.gateway;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * KI-2's seam, wired-and-working pin: the estate's {@code TestRestTemplate} carries the
 * {@code Connection: close} interceptor (identity — the exact seam, not a lookalike) and still
 * round-trips a real request. Mutation: drop the interceptor from the builder → red.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=test-client-no-reuse")
@ActiveProfiles("test")
class TestClientNoReuseTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;

    @Test
    @DisplayName("every TestRestTemplate forbids connection reuse — the seam is wired, by identity, and still round-trips")
    void noReuseInterceptorIsWiredAndWorking() {
        assertThat(rest.getRestTemplate().getInterceptors())
                .as("the exact CONNECTION_CLOSE seam, not a lookalike")
                .contains(TestClientNoReuse.CONNECTION_CLOSE);

        var health = rest.getForEntity("http://localhost:" + port + "/actuator/health", String.class);
        assertThat(health.getStatusCode().is2xxSuccessful()).isTrue();
    }
}
