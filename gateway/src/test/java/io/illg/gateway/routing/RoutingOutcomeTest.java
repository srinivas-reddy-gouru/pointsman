package io.illg.gateway.routing;

import io.illg.gateway.routing.bandit.BanditStrategy;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.routing.strategy.RoutingDecision;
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
    void aBanditDecisionCarriesThePolicyIssuedIdThroughToTheOutcome() {
        RoutingDecision decision = new RoutingDecision(ARM, "policy-d-42", BanditStrategy.NAME);

        RoutingOutcome outcome = RoutingOutcome.from(decision, 1234L);

        assertThat(outcome.decisionId()).isEqualTo("policy-d-42");
        assertThat(outcome.callStartMs()).isEqualTo(1234L);
        assertThat(outcome.armId()).isEqualTo(ARM.id());
        assertThat(outcome.strategy()).isEqualTo(BanditStrategy.NAME);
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

        RoutingOutcome first = new RoutingOutcome("d-1", 1L, ARM.id(), BanditStrategy.NAME);
        RoutingOutcome second = new RoutingOutcome("d-2", 2L, ARM.id(), BanditStrategy.NAME);
        capture.record(first);
        capture.record(second);

        // Tier moves (escalate/downgrade) re-decide; the LAST decision is the one that served —
        // the same overwrite semantics the ThreadLocal had.
        assertThat(capture.get()).isSameAs(second);
    }
}
