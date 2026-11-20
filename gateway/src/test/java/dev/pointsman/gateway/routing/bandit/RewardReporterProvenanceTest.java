package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * WP3 1c: the reward payload SELF-DESCRIBES its origin — (tenant, task_type, arm) split off the
 * outcome's sampling key, plus the decision provenance — so the learner records how every reward's
 * decision was made and blind-period data stays distinguishable forever.
 */
class RewardReporterProvenanceTest {

    private final PolicyClient policyClient = mock(PolicyClient.class);
    private final RewardReporter reporter = new RewardReporter(
            policyClient,
            new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null)),
            TestRegistries.ofPricing(new PricingProperties(Map.of())),
            null,   // DecisionLogger (R2) — null-guarded in unit fixtures
            new RewardProperties(2000L, 1.0, null, null, null),
            java.util.Optional.empty(),
            dev.pointsman.gateway.observability.GatewayTracing.disabled(),
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
            100, 3, 1, 1_000, 15, 1_000);

    @Test
    void uniformPriorRewardCarriesItsProvenanceAndTheServedArm() {
        RoutingOutcome outcome = new RoutingOutcome("gw-d-7", System.currentTimeMillis(),
                "anthropic:claude-haiku-4-5", BanditStrategy.NAME,
                "tenant-42:code", BanditStrategy.PROVENANCE_UNIFORM_PRIOR, null);

        reporter.reportAsync(outcome, 120L, "claude-haiku-4-5", new Usage(10, 5, 15), "stop", null);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));   // 1d: delivery rides the bounded queue

        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient).rewardOrThrow(sent.capture());
        PolicyRewardRequest wire = sent.getValue();
        assertThat(wire.decisionId()).isEqualTo("gw-d-7");
        assertThat(wire.tenant()).isEqualTo("tenant-42");
        assertThat(wire.taskType()).isEqualTo("code");
        assertThat(wire.arm()).isEqualTo("anthropic:claude-haiku-4-5");   // the arm that SERVED
        assertThat(wire.decisionProvenance()).isEqualTo("uniform_prior"); // …and HOW it was chosen
    }

    @Test
    void feedbackCarriesTheExplicitWeightAndTheRequestRewardCarriesNone() {
        // The whole point of the weight travelling: an explicit rating arrives too late to be
        // composed with latency and length, so it must carry on the wire the weight it would
        // have had in the composition. Without it the two events are equal and a fast,
        // well-formed, CONFIDENTLY WRONG arm pins at exactly 0.5 forever.
        RoutingOutcome outcome = new RoutingOutcome("gw-d-9", System.currentTimeMillis(),
                "openai:gpt-4o-mini", BanditStrategy.NAME,
                "tenant-42:chat", BanditStrategy.PROVENANCE_POSTERIOR, null);
        reporter.reportAsync(outcome, 80L, "gpt-4o-mini", new Usage(10, 5, 15), "stop",
                java.util.UUID.fromString("00000000-0000-0000-0000-0000000000aa"));
        reporter.reportFeedback("gw-d-9", 0.0,
                java.util.UUID.fromString("00000000-0000-0000-0000-0000000000aa"));
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient, org.mockito.Mockito.atLeast(2)).rewardOrThrow(sent.capture());

        PolicyRewardRequest request = sent.getAllValues().stream()
                .filter(w -> w.qualityScore() == null).findFirst().orElseThrow();
        PolicyRewardRequest feedback = sent.getAllValues().stream()
                .filter(w -> w.qualityScore() != null).findFirst().orElseThrow();

        assertThat(request.weight())
                .as("the request-time reward IS the composition - it carries no extra weight")
                .isEqualTo(1.0);
        assertThat(feedback.weight())
                .as("the late rating carries the preference-derived weight p/(1-p) - at the "
                        + "0.3 default, 3/7 - or the knob is dead on the path where quality "
                        + "actually arrives")
                .isCloseTo(0.3 / 0.7, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void posteriorRewardIsDistinguishableOnTheSameWire() {
        RoutingOutcome outcome = new RoutingOutcome("gw-d-8", System.currentTimeMillis(),
                "openai:gpt-4o-mini", BanditStrategy.NAME,
                "tenant-42:chat", BanditStrategy.PROVENANCE_POSTERIOR, null);

        reporter.reportAsync(outcome, 80L, "gpt-4o-mini", new Usage(10, 5, 15), "stop", null);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient).rewardOrThrow(sent.capture());
        assertThat(sent.getValue().decisionProvenance()).isEqualTo("posterior");
    }

    // ---- M-2: the rating that lands on an instance which did not decide -------------------

    private RewardReporter instance(PolicyClient client, DecisionEnvelopeSeal seal,
                                    io.micrometer.core.instrument.MeterRegistry meters) {
        RewardReporter reporter = new RewardReporter(client,
                new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null)),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
                null, new RewardProperties(2000L, 1.0, null, null, null),
                java.util.Optional.empty(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                meters, 100, 3, 1, 1_000, 15, 1_000);
        reporter.setEnvelopeSeal(seal);
        return reporter;
    }

    /**
     * Multi-instance slice B, finding M-2. Correlation lived in an in-process memo, so behind a
     * round-robin balancer a rating reached the deciding instance with probability 1/N and was
     * otherwise dropped and counted - and because the late-explicit weight is p/(1-p), the
     * survivors were an arbitrary sample carrying up to ninety-nine observations of weight each.
     *
     * <p>The claim asserted here is the BELIEF MOVING, not the envelope verifying: instance B
     * never saw this decision, and what must happen is that the learner receives a quality reward
     * for the arm instance A served, carrying the late weight. Asserting a 202 from the endpoint
     * would pass either way - the door accepts an unknown decision id by design.
     */
    @Test
    void aRatingSubmittedToAnInstanceThatDidNotDecideStillMovesTheBelief() {
        var seal = new DecisionEnvelopeSeal("estate-pepper-not-a-real-one", 15);
        java.util.UUID caller = java.util.UUID.fromString("00000000-0000-0000-0000-0000000000aa");

        PolicyClient policyA = mock(PolicyClient.class);
        RewardReporter instanceA = instance(policyA, seal,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        RoutingOutcome decided = new RoutingOutcome("gw-m2-fanout", System.currentTimeMillis(),
                "anthropic:claude-haiku-4-5", BanditStrategy.NAME, "tenant-42:code",
                BanditStrategy.PROVENANCE_POSTERIOR, null);
        String receipt = instanceA.sealDecision(decided, caller).orElseThrow();

        PolicyClient policyB = mock(PolicyClient.class);
        var metersB = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        RewardReporter instanceB = instance(policyB, seal, metersB);   // an empty memo: it did not decide

        assertThat(instanceB.reportFeedback(receipt, 1.0, caller)).isTrue();
        instanceB.awaitIdle(java.time.Duration.ofSeconds(5));

        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyB).rewardOrThrow(sent.capture());
        PolicyRewardRequest wire = sent.getValue();
        assertThat(wire.decisionId()).isEqualTo("gw-m2-fanout");
        assertThat(wire.arm()).as("the arm INSTANCE A served").isEqualTo("anthropic:claude-haiku-4-5");
        assertThat(wire.tenant()).isEqualTo("tenant-42");
        assertThat(wire.taskType()).isEqualTo("code");
        assertThat(wire.qualityScore()).isEqualTo(1.0);
        assertThat(wire.weight())
                .as("the late-explicit weight travels with the event, exactly as on the memo route")
                .isEqualTo(new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null))
                        .lateExplicitWeight("code"));
        assertThat(metersB.counter("gateway.bandit.feedback.uncorrelated").count())
                .as("a correlation that succeeds leaves the observable at zero")
                .isEqualTo(0.0);

        // The anti-poisoning ownership check crosses instances with it: another key holding the
        // same receipt cannot reward it, because the owner is bound into the signature.
        assertThat(instanceB.reportFeedback(receipt, 0.0, java.util.UUID.randomUUID())).isFalse();
        assertThat(metersB.counter("gateway.bandit.feedback.unauthorized").count()).isEqualTo(1.0);
    }

    /**
     * The envelope is minted from the capture, so it carries the arm that SERVED - the property
     * that stops feedback reintroducing 8.2 (a reward landing on the arm that was merely picked).
     * Asserted directly rather than resting on the header's mint site staying where it is.
     */
    @Test
    void theEnvelopeCarriesTheServedArmNotThePickedOne() {
        var seal = new DecisionEnvelopeSeal("estate-pepper-not-a-real-one", 15);
        java.util.UUID caller = java.util.UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        RewardReporter instanceA = instance(mock(PolicyClient.class), seal,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        capture.record(new RoutingOutcome("gw-m2-ladder", System.currentTimeMillis(),
                "openai:gpt-4o-mini", BanditStrategy.NAME, "tenant-42:code",
                BanditStrategy.PROVENANCE_POSTERIOR, null));
        // the ladder walked: the pick failed and another arm served
        capture.record(capture.get().withArm("anthropic:claude-haiku-4-5"));

        String receipt = instanceA.sealDecision(capture.get(), caller).orElseThrow();

        assertThat(seal.open(receipt, caller).envelope().armId())
                .isEqualTo("anthropic:claude-haiku-4-5");
    }
}
