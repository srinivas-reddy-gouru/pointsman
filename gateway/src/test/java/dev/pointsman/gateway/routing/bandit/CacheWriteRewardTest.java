package dev.pointsman.gateway.routing.bandit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RULING 2: a request that WROTE a prompt-cache entry contributes no cost signal.
 *
 * <p>A cache write is billed at a premium over base input — the caller pays once so later turns
 * are cheap. Reward is scoped to a single decision, so the learner sees the investment and never
 * the return. Penalising it would teach the bandit to avoid the cheapest long-run behaviour
 * available; pricing the write at base input would be a made-up number that hides the problem.
 * Omitting the component is the honest option, and {@link RewardComputer} already composes over
 * present components only.
 *
 * <p><b>The structural limit this exposes</b> — single-decision reward cannot value an amortised
 * cost — is the third instance of the bandit's decision scope not matching the thing being
 * optimised, and is written up in {@code docs/project/research/bandit-routing-research.md}.
 */
class CacheWriteRewardTest {

    private final RewardComputer computer =
            new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null));

    private static RewardComputer.RewardSignals signals(boolean wroteCache) {
        return new RewardComputer.RewardSignals(
                false, 400, "stop", 100, 50,
                0.004, List.of(0.001, 0.004, 0.010),   // a real spread: cost would score
                null, null, wroteCache);
    }

    @Test
    @DisplayName("an ordinary request scores a cost component")
    void costScoresNormallyWithoutACacheWrite() {
        var breakdown = computer.compute(signals(false), "_anon");

        assertThat(breakdown.components())
                .as("the candidate spread is real, so the cost component is present - this is the "
                        + "control that makes the next test mean something")
                .containsKey(RewardProperties.COST);
    }

    @Test
    @DisplayName("a cache-writing request contributes NO cost component - not a zero, an absence")
    void aCacheWriteOmitsTheCostComponent() {
        var breakdown = computer.compute(signals(true), "_anon");

        assertThat(breakdown.components())
                .as("absent from numerator AND denominator - imputing zero would score the request "
                        + "as maximally expensive, which is the backwards lesson")
                .doesNotContainKey(RewardProperties.COST);
    }

    @Test
    @DisplayName("the other components still score it - the request is not discarded")
    void everythingElseStillScores() {
        var breakdown = computer.compute(signals(true), "_anon");

        assertThat(breakdown.components())
                .as("only the cost signal is missing; latency and the rest still teach the learner")
                .isNotEmpty();
        assertThat(breakdown.reward())
                .as("and the composed reward is a real number, not a degenerate one")
                .isBetween(0.0, 1.0);
    }

    @Test
    @DisplayName("omitting cost does not silently drag the reward toward zero")
    void omissionIsNotAPenalty() {
        double withCost = computer.compute(signals(false), "_anon").reward();
        double withoutCost = computer.compute(signals(true), "_anon").reward();

        // The whole point of composing over present components: removing one renormalises the
        // denominator rather than scoring the request badly. A cache write must not be a penalty
        // wearing a different name.
        assertThat(withoutCost)
                .as("a cache-writing request must not score worse merely for having written one")
                .isGreaterThanOrEqualTo(withCost - 1e-9);
    }
}
