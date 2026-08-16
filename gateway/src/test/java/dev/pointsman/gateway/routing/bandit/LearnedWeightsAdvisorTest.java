package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * R5 acceptance 3–5 at the advisor level: correct weight derivation (posterior means,
 * proportional, all arms keep share), the confidence gate both directions at the boundary, and
 * the degradation ladder's fail-static bottom (learner down → static weights).
 */
class LearnedWeightsAdvisorTest {

    private static final RouteCandidate A = new RouteCandidate("openai:gpt-4o-mini", "openai", "gpt-4o-mini", 5);
    private static final RouteCandidate B = new RouteCandidate("anthropic:claude-haiku-4-5", "anthropic", "claude-haiku-4-5", 5);
    private static final String KEY = "t1:chat";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BanditParametersRegistry parameters =
            new BanditParametersRegistry(mock(PolicyClient.class), meters);
    private final LearnedWeightsAdvisor advisor = new LearnedWeightsAdvisor(parameters, meters, 30);

    private void publish(Beta a, Beta b) {
        parameters.swap(new BanditParameters(1, Map.of(KEY, Map.of(A.id(), a, B.id(), b)),
                System.currentTimeMillis()));
    }

    // ── acceptance 3: derivation — better mean → proportionally more, all arms keep share ──

    @Test
    void weightsAreProportionalToPosteriorMeansAndEveryArmKeepsShare() {
        publish(new Beta(81, 21), new Beta(31, 71));   // means 0.794… and 0.304…, both ≥30 pulls

        List<RouteCandidate> learned = advisor.learnedCandidates(KEY, List.of(A, B)).orElseThrow();

        double meanA = 81.0 / 102.0;
        double meanB = 31.0 / 102.0;
        int expectedA = (int) Math.round(1000 * meanA / (meanA + meanB));
        assertThat(learned.get(0).weight()).isEqualTo(expectedA);      // ∝ posterior mean
        assertThat(learned.get(1).weight()).isGreaterThan(0);          // every arm keeps share
        assertThat(learned.get(0).weight()).isGreaterThan(learned.get(1).weight() * 2);
    }

    // ── acceptance 4: the confidence gate, both directions, at the boundary ──

    @Test
    void gateEngagesExactlyAtTheEvidenceBoundary() {
        // α+β−2 = 29 < 30 on arm B → gate FAILS → static (empty).
        publish(new Beta(50, 20), new Beta(16, 15));
        assertThat(advisor.learnedCandidates(KEY, List.of(A, B))).isEmpty();
        assertThat(meters.get("gateway.learned_weights.decisions").tag("mode", "static")
                .counter().count()).isEqualTo(1.0);

        // One more observation: α+β−2 = 30 ≥ 30 on every arm → gate PASSES → learned.
        publish(new Beta(50, 20), new Beta(17, 15));
        assertThat(advisor.learnedCandidates(KEY, List.of(A, B))).isPresent();
        assertThat(meters.get("gateway.learned_weights.decisions").tag("mode", "learned")
                .counter().count()).isEqualTo(1.0);
    }

    // ── acceptance 5: the ladder's bottom — learner down → static, never worse ──

    @Test
    void learnerDownOrKeyUnpublishedFallsBackToStatic() {
        // No snapshot at all (learner never up): the 1b fail-static path.
        assertThat(advisor.learnedCandidates(KEY, List.of(A, B))).isEmpty();

        // Snapshot present but the KEY unpublished: same fallback.
        parameters.swap(new BanditParameters(1, Map.of("other:chat",
                Map.of(A.id(), new Beta(99, 1))), System.currentTimeMillis()));
        assertThat(advisor.learnedCandidates(KEY, List.of(A, B))).isEmpty();

        // An arm MISSING from the published key (new candidate): gate fails → static.
        publish(new Beta(99, 1), new Beta(1, 1));   // B has 0 pulls
        Optional<List<RouteCandidate>> result = advisor.learnedCandidates(KEY, List.of(A, B));
        assertThat(result).isEmpty();
    }
}
