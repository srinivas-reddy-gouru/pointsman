package dev.pointsman.gateway.observability;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The clean-absence proof: with the master switch OFF (the test profile's default — the same
 * flag that silences tracing), THIS context creates no log bridge at all — no export machinery
 * touches the logging path, no endpoint is dialed, and the app boots and serves normally.
 * Absence is a designed state (the P4b discipline), not a degraded one.
 *
 * <p>Asserted per-CONTEXT (no {@code OtelLogBridge} bean) rather than on the root logger: the
 * logback root is JVM-wide, so an enabled context elsewhere in the same test JVM legitimately
 * attaches (and detaches on close — the bridge's DisposableBean contract, which this suite
 * initially caught missing).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class OtlpLogExportAbsenceTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;

    @Autowired ApplicationContext context;

    @Test
    @DisplayName("switch off → this context creates NO log bridge, and the app serves")
    void switchOffMeansNoBridgeAndANormalBoot() {
        assertThat(context.getBeansOfType(OtlpLogExportConfig.OtelLogBridge.class))
                .as("no OTLP log bridge when the switch is off").isEmpty();
        // and the gateway is simply a gateway: boots, serves
        assertThat(rest.getForEntity("http://localhost:" + port + "/actuator/health", String.class)
                .getStatusCode().is2xxSuccessful()).isTrue();
    }
}
