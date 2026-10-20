package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.pipeline.ExecutionResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Native usage trust (20 October 2026), U07: a provider usage the gateway could not trust is a CHARGE, never a measured
 * cost. The learner's reward takes no cost and no token counts from it (the reason is the learner's existing
 * {@code invalid_usage}, so the policy service's closed vocabulary is unchanged), and no later path - a cache replay,
 * a coalesced follower - turns it back into an OBSERVED provider report or a second bill.
 */
class UntrustedUsageLearningTest {

    private static final Usage UNTRUSTED = new Usage(40, 100, 140)
            .unverifiedBecause("reasoning_exceeds_completion: completion_tokens=8 reasoning_tokens=13");

    @Test
    @DisplayName("the reward takes no cost from an untrusted usage, even though it carries plausible counts")
    void theRewardTakesNoCostFromAnUntrustedUsage() {
        assertThat(RewardReporter.usageProblem(UNTRUSTED)).isEqualTo("invalid_usage");
        assertThat(RewardReporter.usageProblem(new Usage(40, 8, 48))).as("a trusted usage still prices").isNull();
    }

    @Test
    @DisplayName("an untrusted usage settles ESTIMATED, and a cache replay or a coalesced follower keeps it ESTIMATED")
    void noLaterPathReclassifiesIt() {
        ExecutionResult upstream = ExecutionResult.upstream("m", "p", null, UUID.randomUUID(), UNTRUSTED, new BigDecimal("0.240000"));
        assertThat(upstream.provenance()).isEqualTo(ExecutionResult.Provenance.ESTIMATED);
        assertThat(upstream.cost()).as("booked, never refunded to zero").isEqualByComparingTo("0.240000");

        ExecutionResult follower = upstream.asCoalesced();
        assertThat(follower.provenance()).isEqualTo(ExecutionResult.Provenance.ESTIMATED);
        assertThat(follower.cost()).as("a follower never pays a second bill").isEqualByComparingTo("0");

        ExecutionResult replay = ExecutionResult.cache("m", UNTRUSTED);
        assertThat(replay.provenance()).isEqualTo(ExecutionResult.Provenance.ESTIMATED);
        assertThat(replay.cost()).isEqualByComparingTo("0");
        assertThat(RewardReporter.usageProblem(replay.usage())).isEqualTo("invalid_usage");
    }
}
