package dev.pointsman.loadtest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The adaptive packet's rating draws (17 Oct 2026): sparse, deterministic, and inside the decision memory. */
class RatingSidecarTest {

    @Test
    @DisplayName("the second deployment is an openai_compatible row at the stub's /b/v1; a null is never copied as text")
    void theSecondDeploymentCopiesNullsAsNulls() throws Exception {
        var openai = SoakScenario.JSON.readTree("{\"name\":\"openai\",\"adapter_type\":\"openai\",\"base_url\":null,"
                + "\"credential_ref\":null,\"credential_resolves\":true,\"quirks\":{},\"extra_headers\":{},\"timeout_ms\":null}");
        var b = SoakScenario.secondDeploymentBody(openai, "http://wiremock:8080/b/v1");
        assertThat(b).containsEntry("name", "openai-b").containsEntry("adapter_type", "openai_compatible")
                .containsEntry("base_url", "http://wiremock:8080/b/v1").containsEntry("enabled", true)
                .containsEntry("credential_ref", "env:OPENAI_API_KEY").doesNotContainKey("timeout_ms");
        assertThat(b.values()).as("no JSON null is ever copied as the text \"null\"").doesNotContain("null");
        assertThat(b.get("quirks")).isEqualTo(java.util.Map.of());
        var withTimeout = SoakScenario.JSON.readTree("{\"adapter_type\":\"openai\",\"quirks\":null,\"timeout_ms\":5000}");
        assertThat(SoakScenario.secondDeploymentBody(withTimeout, "b")).containsEntry("timeout_ms", 5000)
                .containsEntry("quirks", null);
    }

    @Test
    @DisplayName("2% of balanced answers are rated, by a pure function of the request number")
    void theRatedShareIsSparseAndDeterministic() {
        int rated = 0;
        int revised = 0;
        int withdrawn = 0;
        int positive = 0;
        for (long n = 0; n < 200_000; n++) {
            assertThat(RatingSidecar.rated(n)).isEqualTo(RatingSidecar.rated(n));
            if (!RatingSidecar.rated(n)) continue;
            rated++;
            int f = RatingSidecar.followUp(n);
            if (f == 1) revised++;
            if (f == 2) withdrawn++;
            if (RatingSidecar.rating(n) == 1) positive++;
            assertThat(RatingSidecar.delaySeconds(n)).isBetween(1L, 300L);
        }
        assertThat(rated / 200_000.0).isBetween(0.018, 0.022);
        assertThat(revised / (double) rated).isBetween(0.08, 0.12);
        assertThat(withdrawn / (double) rated).isBetween(0.035, 0.065);
        assertThat(positive / (double) rated).isBetween(0.45, 0.55);
    }
}
