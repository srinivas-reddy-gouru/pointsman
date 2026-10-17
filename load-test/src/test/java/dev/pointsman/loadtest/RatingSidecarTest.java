package dev.pointsman.loadtest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The adaptive packet's rating draws (17 Oct 2026): sparse, deterministic, and inside the decision memory. */
class RatingSidecarTest {

    @Test
    @DisplayName("the second deployment is an openai_compatible row at the stub's /b; a null is never copied as text")
    void theSecondDeploymentCopiesNullsAsNulls() throws Exception {
        var openai = SoakScenario.JSON.readTree("{\"name\":\"openai\",\"adapter_type\":\"openai\",\"base_url\":null,"
                + "\"credential_ref\":null,\"credential_resolves\":true,\"quirks\":{},\"extra_headers\":{},\"timeout_ms\":null}");
        var b = SoakScenario.secondDeploymentBody(openai, "http://wiremock:8080/b");
        assertThat(b).containsEntry("name", "openai-b").containsEntry("adapter_type", "openai_compatible")
                .containsEntry("base_url", "http://wiremock:8080/b").containsEntry("enabled", true)
                .containsEntry("credential_ref", "env:OPENAI_API_KEY").doesNotContainKey("timeout_ms");
        assertThat(b.values()).as("no JSON null is ever copied as the text \"null\"").doesNotContain("null");
        assertThat(b.get("quirks")).isEqualTo(java.util.Map.of());
        var withTimeout = SoakScenario.JSON.readTree("{\"adapter_type\":\"openai\",\"quirks\":null,\"timeout_ms\":5000}");
        assertThat(SoakScenario.secondDeploymentBody(withTimeout, "b")).containsEntry("timeout_ms", 5000)
                .containsEntry("quirks", null);
    }

    @Test
    @DisplayName("0.5% of balanced answers are rated by default, by a pure function of the request number")
    void theRatedShareIsSparseAndDeterministic() {
        int rated = 0;
        int revised = 0;
        int withdrawn = 0;
        int positive = 0;
        for (long n = 0; n < 1_000_000; n++) {
            assertThat(RatingSidecar.rated(n)).isEqualTo(RatingSidecar.rated(n));
            if (!RatingSidecar.rated(n)) continue;
            rated++;
            int f = RatingSidecar.followUp(n);
            if (f == 1) revised++;
            if (f == 2) withdrawn++;
            if (RatingSidecar.rating(n) == 1) positive++;
            assertThat(RatingSidecar.delaySeconds(n)).isBetween(1L, 300L);
        }
        assertThat(rated / 1_000_000.0).isBetween(0.0045, 0.0055);
        assertThat(revised / (double) rated).isBetween(0.08, 0.12);
        assertThat(withdrawn / (double) rated).isBetween(0.035, 0.065);
        assertThat(positive / (double) rated).isBetween(0.45, 0.55);
    }

    @Test
    @DisplayName("posts are paced at least one spacing apart, in the order they come due, delayed and never dropped")
    void postsArePacedUnderTheFeedbackLimit() {
        var pacer = new RatingSidecar.Pacer(15_000);
        assertThat(pacer.reserve(1_000)).as("the first post goes now").isEqualTo(1_000);
        assertThat(pacer.reserve(2_000)).as("a burst waits for its slot").isEqualTo(16_000);
        assertThat(pacer.reserve(2_500)).isEqualTo(31_000);
        assertThat(pacer.reserve(100_000)).as("after a quiet spell, now again").isEqualTo(100_000);
        // a gateway bucket of 5 a minute refills one token every 12 s: posts 15 s apart never empty it, whatever the burst
        long last = Long.MIN_VALUE;
        double tokens = 5;
        var burst = new RatingSidecar.Pacer(RatingSidecar.SPACING_MS);
        for (int i = 0; i < 500; i++) {
            long slot = burst.reserve(200_000);
            if (last != Long.MIN_VALUE) {
                assertThat(slot - last).isGreaterThanOrEqualTo(RatingSidecar.SPACING_MS);
                tokens = Math.min(5, tokens + (slot - last) * 5 / 60_000.0);
            }
            assertThat(tokens).as("post %d finds a token", i).isGreaterThanOrEqualTo(1);
            tokens -= 1;
            last = slot;
        }
        assertThat(RatingSidecar.SPACING_MS).as("the default spacing is above the bucket's refill interval").isGreaterThan(12_000);
    }
}
