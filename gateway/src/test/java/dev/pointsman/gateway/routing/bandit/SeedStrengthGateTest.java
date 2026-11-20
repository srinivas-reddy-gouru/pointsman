package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The JVM half of R7's fourth reason for the default prior strength.
 *
 * <p>The learned-weights override engages only when EVERY candidate arm has
 * {@code alpha + beta - 2 >= min-pulls} (default 30), and that count cannot tell an offline prior
 * from observed traffic. So a prior at or above the gate would silently satisfy a gate whose whole
 * meaning is "we have watched this arm work HERE" - the override would start replacing an
 * operator's static weights on the strength of a bake-off nobody ran on their traffic.
 *
 * <p>The learner's default is 10, which leaves the gate meaning what it says. That is a
 * RELATIONSHIP between two numbers owned by two services, so it is pinned on both sides: the
 * Python half is {@code test_the_default_strength_stays_under_the_gateways_confidence_gate}.
 */
class SeedStrengthGateTest {

    /** The learner's BANDIT_SEED_STRENGTH default, restated here as the thing being compared. */
    private static final double LEARNER_SEED_STRENGTH = 10.0;

    private static final String KEY = "t:mmlu";
    private static final List<RouteCandidate> CANDIDATES = List.of(
            new RouteCandidate("grok:grok-4.3", "grok", "grok-4.3", 1, false),
            new RouteCandidate("deepseek:deepseek-chat", "deepseek", "deepseek-chat", 1, false));

    /** A posterior holding exactly {@code n} pseudo-observations at mean {@code p}. */
    private static Beta seeded(double n, double p) {
        return new Beta(1.0 + n * p, 1.0 + n * (1.0 - p));
    }

    private static LearnedWeightsAdvisor advisorOver(Map<String, Beta> arms) {
        BanditParametersRegistry registry = Mockito.mock(BanditParametersRegistry.class);
        Mockito.when(registry.current())
                .thenReturn(new BanditParameters(1L, Map.of(KEY, arms), System.currentTimeMillis()));
        return new LearnedWeightsAdvisor(registry, new SimpleMeterRegistry(), 30);
    }

    /**
     * M-SEED-STAYS-UNDER-THE-GATE. Arms carrying ONLY the default-strength prior do not satisfy the
     * confidence gate: the override stays out and the operator's static weights serve, exactly as
     * they do for an arm nobody has any evidence about.
     */
    @Test
    void M_SEED_STAYS_UNDER_THE_GATE_aPriorAloneNeverEngagesTheLearnedWeightsOverride() {
        LearnedWeightsAdvisor advisor = advisorOver(Map.of(
                "grok:grok-4.3", seeded(LEARNER_SEED_STRENGTH, 0.93),
                "deepseek:deepseek-chat", seeded(LEARNER_SEED_STRENGTH, 0.82)));

        assertThat(advisor.learnedCandidates(KEY, CANDIDATES)).isEmpty();
    }

    /**
     * M-SEED-GATE-IS-A-RELATIONSHIP. The pin above is only meaningful if the gate would ENGAGE at a
     * higher count - otherwise it could be passing because the advisor is broken. A prior at the
     * gate's own threshold does engage it, which is precisely the hazard the default avoids and
     * why raising BANDIT_SEED_STRENGTH to 30 is a decision with a consequence, not a dial.
     */
    @Test
    void M_SEED_GATE_IS_A_RELATIONSHIP_aPriorAtTheThresholdWouldEngageIt() {
        LearnedWeightsAdvisor advisor = advisorOver(Map.of(
                "grok:grok-4.3", seeded(30.0, 0.93),
                "deepseek:deepseek-chat", seeded(30.0, 0.82)));

        assertThat(advisor.learnedCandidates(KEY, CANDIDATES))
                .as("a 30-observation prior satisfies a 30-pull gate - offline data would be "
                        + "indistinguishable from watched traffic")
                .isPresent();
    }

    /**
     * M-SEED-PLUS-LIVE-ENGAGES. The prior is not wasted: it counts toward the gate alongside live
     * traffic, so a seeded arm reaches the override sooner than a cold one. That is the intended
     * behaviour and the reason the two numbers have to be chosen together rather than separately.
     */
    @Test
    void M_SEED_PLUS_LIVE_ENGAGES_thePriorCountsTowardTheGateAlongsideTraffic() {
        LearnedWeightsAdvisor advisor = advisorOver(Map.of(
                "grok:grok-4.3", new Beta(1.0 + 9.3 + 15, 1.0 + 0.7 + 5),      // 10 prior + 20 live
                "deepseek:deepseek-chat", new Beta(1.0 + 8.2 + 14, 1.0 + 1.8 + 6)));

        assertThat(advisor.learnedCandidates(KEY, CANDIDATES)).isPresent();
    }
}
