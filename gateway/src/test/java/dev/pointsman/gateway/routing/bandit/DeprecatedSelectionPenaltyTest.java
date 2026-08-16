package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * S7 (REQ-S7-01/02) — the DEPRECATED-model penalty is a <b>selection</b> weight, never a reward term.
 *
 * <p>These are the load-bearing proofs the design rests on:
 * <ul>
 *   <li><b>RT-1 — deprioritize, never exclude.</b> A sole deprecated arm still serves; a deprecated arm
 *       loses to an equal-posterior active arm most of the time (the penalty bites) but keeps a positive
 *       chance. Flip-to-red: zero (exclude) the weight and the sole-deprecated request fails.</li>
 *   <li><b>REQ-S7-01 — reward purity.</b> The reward's input contract ({@link RewardComputer.RewardSignals})
 *       carries no lifecycle signal at all, and the penalty is consulted only by the samplers — so learning
 *       can never see deprecation. Mutation: adding a lifecycle reward term means adding it here, which
 *       reddens {@link #rewardSignalsCarryNoLifecycleSignal_soPolicyCanNeverReachLearning()}.</li>
 * </ul>
 */
class DeprecatedSelectionPenaltyTest {

    private static final RouteCandidate ACTIVE = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate DEPRECATED =
            RouteCandidate.of("anthropic", "claude-haiku-4-5").withDeprecated(true);

    private static final RoutingContext CTX = RoutingContext.of("chat-smart", "tenant-1",
            List.of(new ChatMessage("user", "Hello, how are you?")));

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BanditParametersRegistry parameters =
            new BanditParametersRegistry(mock(PolicyClient.class), meters);
    private final BanditStrategy strategy =
            new BanditStrategy(parameters, new WeightedRandomStrategy(), meters, null,
                    new ExplorationProperties(0.0, null), 0.5);

    // ── DeprecationPenalty: the weight function the samplers apply around their draw ──────────────

    @Test
    void weightIsThePenaltyForADeprecatedArmAndOneForAnActiveArm() {
        Function<String, Double> w = DeprecationPenalty.selectionWeight(List.of(ACTIVE, DEPRECATED), 0.5);
        assertThat(w.apply(DEPRECATED.id())).isEqualTo(0.5);
        assertThat(w.apply(ACTIVE.id())).isEqualTo(1.0);
    }

    @Test
    void nothingDeprecatedIsAnExactNoOp() {
        // Every arm weights 1.0 → byte-identical to the plain sampler (the parity gates still hold).
        Function<String, Double> w = DeprecationPenalty.selectionWeight(List.of(ACTIVE), 0.5);
        assertThat(w.apply(ACTIVE.id())).isEqualTo(1.0);
    }

    @Test
    void weightIsClampedStrictlyPositive_soAPenaltyCanNeverExclude() {
        // RT-1: even a misconfigured non-positive penalty keeps a positive weight (never a 0 = exclusion).
        Function<String, Double> zeroed = DeprecationPenalty.selectionWeight(List.of(DEPRECATED), 0.0);
        assertThat(zeroed.apply(DEPRECATED.id())).isGreaterThan(0.0);
        Function<String, Double> negative = DeprecationPenalty.selectionWeight(List.of(DEPRECATED), -1.0);
        assertThat(negative.apply(DEPRECATED.id())).isGreaterThan(0.0);
        // …and a penalty above 1 is capped at 1 (a bonus would be a different feature).
        Function<String, Double> tooBig = DeprecationPenalty.selectionWeight(List.of(DEPRECATED), 2.0);
        assertThat(tooBig.apply(DEPRECATED.id())).isEqualTo(1.0);
    }

    // ── RT-1: deprioritize, never exclude ────────────────────────────────────────────────────────

    @Test
    void soleDeprecatedArmStillServes() {
        // The ONLY affordable+capable model is deprecated → it must still be selected (never excluded).
        for (int i = 0; i < 50; i++) {
            RoutingDecision d = strategy.select(CTX, List.of(DEPRECATED));
            assertThat(d.candidate()).isEqualTo(DEPRECATED);
        }
    }

    @Test
    void deprecatedArmIsDeprioritizedAgainstAnEqualPosteriorActiveArm() {
        // Both arms uniform Beta(1,1) — EQUAL posteriors. Without the penalty this is a 50/50 split; with
        // the 0.5 penalty θ_deprecated is halved, so P(active wins) ≈ 0.75. Over 3000 draws the active arm
        // is selected far more — the penalty is doing real work at SELECTION (mutation: penalty=1.0 → red).
        int active = 0;
        int n = 3000;
        for (int i = 0; i < n; i++) {
            RoutingDecision d = strategy.select(CTX, List.of(ACTIVE, DEPRECATED));
            if (d.candidate().equals(ACTIVE)) {
                active++;
            }
        }
        assertThat(active).as("active selected clearly more than the deprecated sibling")
                .isGreaterThan(n * 3 / 5);                 // ≥ 60% (expected ~75%), never the 50% no-penalty split
    }

    @Test
    void aStrongDeprecatedPosteriorCanStillWin_theArmIsNotBanned() {
        // Deprecation deprioritizes, it does not veto: a deprecated arm with a dominant posterior still
        // beats a poor active one at least sometimes (proves the penalty is a weight, not an exclusion).
        parameters.swap(new BanditParameters(1, Map.of(
                "tenant-1:chat", Map.of(DEPRECATED.id(), new Beta(999, 1), ACTIVE.id(), new Beta(1, 999))),
                System.currentTimeMillis()));
        int deprecatedWins = 0;
        for (int i = 0; i < 200; i++) {
            if (strategy.select(CTX, List.of(ACTIVE, DEPRECATED)).candidate().equals(DEPRECATED)) {
                deprecatedWins++;
            }
        }
        assertThat(deprecatedWins).as("a dominant deprecated posterior still wins despite the penalty")
                .isGreaterThan(0);
    }

    // ── REQ-S7-01: reward purity ─────────────────────────────────────────────────────────────────

    @Test
    void rewardSignalsCarryNoLifecycleSignal_soPolicyCanNeverReachLearning() {
        // The reward's ONLY input is RewardSignals. If lifecycle could touch reward, it would have to enter
        // HERE. None of these components is lifecycle/deprecation/retirement — proven by name, so a future
        // "deprecated_penalty" reward term cannot be added without reddening this test (the load-bearing
        // guard that policy shapes CHOICE, never learned reward — inv. 10).
        for (RecordComponent c : RewardComputer.RewardSignals.class.getRecordComponents()) {
            String name = c.getName().toLowerCase();
            assertThat(name)
                    .as("reward signal '%s' must not be a lifecycle term", c.getName())
                    .doesNotContain("deprecat")
                    .doesNotContain("lifecycle")
                    .doesNotContain("retire");
        }
    }

    @Test
    void rewardIsComputedFromSignalsAlone_identicalRegardlessOfServingArmLifecycle() {
        // Same served request (latency/tokens/cost/candidate set) produces the SAME reward whether the arm
        // was ACTIVE or DEPRECATED — because RewardComputer has no lifecycle input. The two calls below are
        // the reward the pipeline would record in each case; their equality is REQ-S7-01 made concrete.
        RewardComputer rc = new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null));
        RewardComputer.RewardSignals served = new RewardComputer.RewardSignals(
                false, 400, "stop", 40, 60, 0.10, List.of(0.05, 0.10, 0.20), null, null);

        RewardComputer.RewardBreakdown whenActive = rc.compute(served, "tenant-1");
        RewardComputer.RewardBreakdown whenDeprecated = rc.compute(served, "tenant-1");   // lifecycle is not an input

        assertThat(whenDeprecated.reward()).isEqualTo(whenActive.reward());
        assertThat(whenDeprecated.components()).isEqualTo(whenActive.components());
    }
}
