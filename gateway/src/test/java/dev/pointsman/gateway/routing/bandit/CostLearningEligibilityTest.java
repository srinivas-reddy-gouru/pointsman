package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AO-R1 (trust completion, 20 Oct 2026): the in-process cost sampler takes a PRICED observation only from a usage the
 * provider reported and the gateway trusted. An untrusted usage (the gateway's conservative booking of numbers that do
 * not add up) and a gateway estimate (no usage reported) teach reliability only, through BOTH entry points: the
 * controller's {@code servedIn} (cost groups and quality profiles) and direct learning's {@code observedIn}. The
 * expectations are written from the sampler's own state, never from the eligibility rule under test.
 */
class CostLearningEligibilityTest {

    static final String SCOPE = "group|ao-r1|cost";
    static final RouteCandidate CHEAP = RouteCandidate.of("v", "cheap");
    static final RouteCandidate DEAR = RouteCandidate.of("v", "dear");

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "cheap", new PricingProperties.ModelRate(new BigDecimal("0.00025"), new BigDecimal("0.002")),
            "dear", new PricingProperties.ModelRate(new BigDecimal("0.001"), new BigDecimal("0.005")))));
    final QualityCostSelector sampler = new QualityCostSelector(meters,
            () -> java.util.random.RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(1L));

    /** 1000 prompt + 200 completion: a provider report the gateway trusted. */
    static Usage observed() {
        return new Usage(1000, 200, 1200);
    }

    /** The same counts, booked by the gateway because the provider's own numbers contradicted each other. */
    static Usage untrusted() {
        return new Usage(1000, 200, 1200).unverifiedBecause("reasoning_exceeds_completion: completion_tokens=8 reasoning_tokens=13");
    }

    /** The gateway's own estimate (the provider reported no usage). */
    static Usage estimate() {
        return new Usage(1000, 200, 1200, null, null, null, Boolean.TRUE);
    }

    QualityCostSelector.ArmView arm(String id) {
        return sampler.arms(SCOPE).stream().filter(a -> (a.provider() + ":" + a.model()).equals(id)).findFirst().orElseThrow();
    }

    // ── servedIn: the controller's entry point (ordinary cost groups and quality profiles share it) ──────────

    @Test
    void servedIn_anObservedUsageIsAPricedObservation() {
        sampler.servedIn(SCOPE, List.of(CHEAP, DEAR), CHEAP, observed(), registry.snapshot(), 1000);
        QualityCostSelector.ArmView a = arm("v:cheap");
        assertThat(a.pricedUpdates()).isEqualTo(1);
        assertThat(a.reliabilityUpdates()).isZero();
        assertThat(a.observations()).isEqualTo(1.0);
    }

    @Test
    void servedIn_anUntrustedUsageTeachesReliabilityOnlyAndNoCost() {
        sampler.servedIn(SCOPE, List.of(CHEAP, DEAR), CHEAP, untrusted(), registry.snapshot(), 1000);
        QualityCostSelector.ArmView a = arm("v:cheap");
        assertThat(a.pricedUpdates()).as("an untrusted booking is never a priced observation").isZero();
        assertThat(a.reliabilityUpdates()).as("the completion still counts").isEqualTo(1);
        assertThat(a.observations()).as("no cost evidence was added").isZero();
        assertThat(a.completed()).as("the success estimate rose").isGreaterThan(0.5);
    }

    @Test
    void servedIn_aGatewayEstimateTeachesReliabilityOnlyAndNoCost() {
        sampler.servedIn(SCOPE, List.of(CHEAP, DEAR), CHEAP, estimate(), registry.snapshot(), 1000);
        QualityCostSelector.ArmView a = arm("v:cheap");
        assertThat(a.pricedUpdates()).as("a gateway estimate is not a provider bill").isZero();
        assertThat(a.reliabilityUpdates()).isEqualTo(1);
        assertThat(a.observations()).isZero();
    }

    @Test
    void servedIn_agingStillAppliesToEarlierEvidenceButNothingIsAdded() {
        sampler.servedIn(SCOPE, List.of(CHEAP, DEAR), CHEAP, observed(), registry.snapshot(), 1000);
        double before = arm("v:cheap").observations();
        sampler.servedIn(SCOPE, List.of(CHEAP, DEAR), DEAR, untrusted(), registry.snapshot(), 1000);
        // the scope discount ages every member once per decision (GAMMA); the untrusted serve adds no cost evidence
        assertThat(arm("v:cheap").observations()).isCloseTo(before * QualityCostSelector.GAMMA, within(1e-12));
        assertThat(arm("v:dear").observations()).isZero();
        assertThat(arm("v:dear").pricedUpdates()).isZero();
        assertThat(arm("v:dear").reliabilityUpdates()).isEqualTo(1);
    }

    // ── observedIn: direct learning's entry point ────────────────────────────────────────────────────────────────

    @Test
    void observedIn_anObservedUsageIsAPricedObservation() {
        sampler.observedIn(SCOPE, CHEAP, observed(), registry.snapshot(), 1000);
        assertThat(arm("v:cheap").pricedUpdates()).isEqualTo(1);
        assertThat(arm("v:cheap").observations()).isEqualTo(1.0);
    }

    @Test
    void observedIn_anUntrustedUsageAgesTheArmAndAddsNoCost() {
        sampler.observedIn(SCOPE, CHEAP, observed(), registry.snapshot(), 1000);
        sampler.observedIn(SCOPE, CHEAP, untrusted(), registry.snapshot(), 1000);
        QualityCostSelector.ArmView a = arm("v:cheap");
        assertThat(a.pricedUpdates()).as("only the trusted report was priced").isEqualTo(1);
        assertThat(a.reliabilityUpdates()).isEqualTo(1);
        // a direct observation ages the arm's own evidence by GAMMA before it adds; the untrusted one adds nothing
        assertThat(a.observations()).isCloseTo(QualityCostSelector.GAMMA, within(1e-12));
    }

    @Test
    void observedIn_aGatewayEstimateAddsNoCost() {
        sampler.observedIn(SCOPE, CHEAP, estimate(), registry.snapshot(), 1000);
        assertThat(arm("v:cheap").pricedUpdates()).isZero();
        assertThat(arm("v:cheap").reliabilityUpdates()).isEqualTo(1);
    }

    // ── DirectRequestLearning: the real caller of observedIn ──────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    static <T> ObjectProvider<T> of(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    @Test
    void directLearning_anUntrustedAnswerTeachesTheCostGroupReliabilityOnly() {
        RoutingProperties props = new RoutingProperties(List.of(), "v", Map.of(
                "g-cost", new RoutingProperties.ModelGroup("bandit", List.of(new RoutingProperties.Candidate("v", "cheap", 1),
                        new RoutingProperties.Candidate("v", "dear", 1)), null, null, null, null, null, "cost")));
        BanditParametersRegistry parameters = new BanditParametersRegistry(mock(PolicyClient.class), meters);
        DirectRequestLearning learning = new DirectRequestLearning("observe", of(props), of(parameters),
                of(mock(RewardReporter.class)), of(sampler), of(registry), meters);
        RoutingOutcome.Capture c = new RoutingOutcome.Capture();
        c.record(new RoutingOutcome(null, System.currentTimeMillis(), "v:cheap", "priority", null, null, List.of("v:cheap")));
        ChatCompletionResponse answer = new ChatCompletionResponse("id", "chat.completion", 0L, "cheap",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), untrusted());
        learning.observe(new DirectObservationScope("tenant-1", "chat", 1000), c, answer, true, false);
        String scope = CostObjectiveScope.scopeOf("tenant-1", "g-cost");
        QualityCostSelector.ArmView a = sampler.arms(scope).stream().filter(x -> x.model().equals("cheap")).findFirst().orElseThrow();
        assertThat(a.pricedUpdates()).as("direct learning took no cost from an untrusted booking").isZero();
        assertThat(a.reliabilityUpdates()).isEqualTo(1);
    }
}
