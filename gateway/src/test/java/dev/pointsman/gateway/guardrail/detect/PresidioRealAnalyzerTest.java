package dev.pointsman.gateway.guardrail.detect;

import dev.pointsman.gateway.guardrail.RestClientTransport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GR-5 hardening tier — REALITY, not behavior: a real Presidio analyzer container proves
 * detect+redact end-to-end on realistic text through the REAL transport (every in-estate pin runs
 * against WireMock; this is the one that catches a wrong guess about the actual API). Heavy
 * (~600MB image, NLP model load at startup) — gated out of the inner loop with the kill-9/soak
 * tests. Run: {@code ./mvnw test -Phardening -Dtest=PresidioRealAnalyzerTest}.
 */
@Tag("hardening")
@Testcontainers(disabledWithoutDocker = true)
class PresidioRealAnalyzerTest {

    @Container
    static final GenericContainer<?> PRESIDIO =
            new GenericContainer<>("mcr.microsoft.com/presidio-analyzer:latest")
                    .withExposedPorts(3000)
                    .waitingFor(Wait.forHttp("/health").forPort(3000)
                            .withStartupTimeout(Duration.ofMinutes(5)));

    @Test
    @DisplayName("a REAL analyzer detects and we redact locally — the API contract holds against reality")
    void realAnalyzerDetectAndRedact() {
        String url = "http://" + PRESIDIO.getHost() + ":" + PRESIDIO.getMappedPort(3000) + "/analyze";
        PresidioEngine engine = new PresidioEngine(new RestClientTransport(), null, url, "", null, 10_000);

        String text = "Please reach me at jane.doe@example.com or call 555-123-4567 about the delivery.";
        PiiPatterns.RedactionResult r = engine.redact(text,
                Set.of(PiiPatterns.Type.EMAIL, PiiPatterns.Type.PHONE));

        assertThat(r.changed()).as("a real analyzer found the entities").isTrue();
        assertThat(r.text()).contains("[REDACTED_EMAIL]")
                .doesNotContain("jane.doe@example.com");
        assertThat(r.count()).isGreaterThanOrEqualTo(1);

        // detect (block mode) against reality — EMAIL, the recognizer with no context-word
        // dependence (the SSN recognizer scores on context enhancers and declined a bare fixture;
        // what reality reliably detects is what the reality test pins).
        assertThat(engine.detect("contact bob.real@example.org for details", Set.of(PiiPatterns.Type.EMAIL)))
                .as("block-mode detect against reality").contains(PiiPatterns.Type.EMAIL);
    }
}
