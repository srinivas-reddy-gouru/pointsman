package dev.pointsman.gateway.guardrail.detect;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GR-5, the engine-switch NEGATIVE half (Ruling G-C): an UNCONFIGURED deployment gets the
 * byte-identical {@link RegexEngine} — the {@code PiiEngine} bean in a default context IS the regex
 * engine, so no transport exists to call and no analyzer is ever contacted (the estate's
 * byte-identical ×2 is the behavioral proof; this pins the wiring). The positive half — presidio
 * configured → the analyzer actually called — is {@code PresidioApiTest}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "pointsman.test.context-fork=gr5-default-engine")
@ActiveProfiles("test")
class PiiEngineDefaultTest {

    @Autowired PiiEngine engine;

    @Test
    @DisplayName("default config → the PiiEngine bean is the byte-identical RegexEngine (no transport in the path)")
    void defaultEngineIsRegex() {
        assertThat(engine).isInstanceOf(RegexEngine.class);
    }
}
