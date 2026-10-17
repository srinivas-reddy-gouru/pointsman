package dev.pointsman.loadtest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The adaptive packet's rating draws (17 Oct 2026): sparse, deterministic, and inside the decision memory. */
class RatingSidecarTest {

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
