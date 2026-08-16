package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.bandit.BanditStrategy;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reward-eligibility contract of the explicit correlation carrier: only a BANDIT-made decision
 * (policy-issued id) is reward-correlatable; every static strategy's locally-generated UUID maps to
 * a null {@code decisionId}, so the controller skips reporting — byte-identical to the old
 * "ThreadLocal never set" behavior for non-bandit paths.
 */
class RoutingOutcomeTest {

    private static final RouteCandidate ARM = RouteCandidate.of("openai", "gpt-4o-mini");

    @Test
    void aBanditDecisionCarriesItsIdAndSamplingKeyThroughToTheOutcome() {
        RoutingDecision decision = new RoutingDecision(ARM, "gw-d-42", BanditStrategy.NAME, "t1:chat", BanditStrategy.PROVENANCE_POSTERIOR);

        RoutingOutcome outcome = RoutingOutcome.from(decision, 1234L);

        assertThat(outcome.decisionId()).isEqualTo("gw-d-42");
        assertThat(outcome.callStartMs()).isEqualTo(1234L);
        assertThat(outcome.armId()).isEqualTo(ARM.id());
        assertThat(outcome.strategy()).isEqualTo(BanditStrategy.NAME);
        assertThat(outcome.samplingKey()).isEqualTo("t1:chat");
        assertThat(outcome.provenance()).isEqualTo(BanditStrategy.PROVENANCE_POSTERIOR);
    }

    @Test
    void withArmRetargetsOnlyTheArm() {
        RoutingOutcome decided = new RoutingOutcome("d-1", 5L, "openai:gpt-4o-mini",
                BanditStrategy.NAME, "t1:chat", BanditStrategy.PROVENANCE_UNIFORM_PRIOR,
                java.util.List.of("openai:gpt-4o-mini", "anthropic:claude-haiku-4-5"));

        RoutingOutcome served = decided.withArm("anthropic:claude-haiku-4-5");

        // Same decision, same key, same clock — only the arm that actually served differs.
        assertThat(served.decisionId()).isEqualTo("d-1");
        assertThat(served.samplingKey()).isEqualTo("t1:chat");
        assertThat(served.callStartMs()).isEqualTo(5L);
        assertThat(served.armId()).isEqualTo("anthropic:claude-haiku-4-5");
        assertThat(served.provenance()).isEqualTo(BanditStrategy.PROVENANCE_UNIFORM_PRIOR);
        assertThat(served.candidateArms()).containsExactly("openai:gpt-4o-mini", "anthropic:claude-haiku-4-5");
    }

    @Test
    void aStaticStrategysLocalUuidNeverBecomesARewardableDecisionId() {
        // Every RoutingDecision carries an id for uniform plumbing — but a weighted-random id must
        // never reach /policy/reward (the policy service has no such decision to update).
        RoutingDecision decision = RoutingDecision.of(ARM, "weighted-random");

        RoutingOutcome outcome = RoutingOutcome.from(decision, 5L);

        assertThat(decision.decisionId()).isNotNull();          // the local UUID exists…
        assertThat(outcome.decisionId()).isNull();              // …but is not reward-correlatable
        assertThat(outcome.strategy()).isEqualTo("weighted-random");   // wired for 1c attribution
        assertThat(outcome.armId()).isEqualTo(ARM.id());
    }

    @Test
    void captureIsPerRequestStartsEmptyAndLastWriteWins() {
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        assertThat(capture.get()).isNull();                     // no decision yet → nothing to reward

        RoutingOutcome first = new RoutingOutcome("d-1", 1L, ARM.id(), BanditStrategy.NAME, "t:chat", null, null);
        RoutingOutcome second = new RoutingOutcome("d-2", 2L, ARM.id(), BanditStrategy.NAME, "t:chat", null, null);
        capture.record(first);
        capture.record(second);

        // Tier moves (escalate/downgrade) re-decide; the LAST decision is the one that served —
        // the same overwrite semantics the ThreadLocal had.
        assertThat(capture.get()).isSameAs(second);
    }
}
