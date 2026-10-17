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
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code pointsman.bandit.learn-from-direct} (16 Oct 2026): a request routed to ONE concrete model teaches the bandit
 * groups that contain it what it COST and whether it RETURNED - never what it was worth.
 */
class DirectRequestLearningTest {

    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "cheap", new PricingProperties.ModelRate(new BigDecimal("0.00025"), new BigDecimal("0.002")),
            "dear", new PricingProperties.ModelRate(new BigDecimal("0.001"), new BigDecimal("0.005")))));
    final QualityCostSelector sampler = new QualityCostSelector(meters,
            () -> java.util.random.RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(1L));
    final RewardReporter reporter = mock(RewardReporter.class);
    final BanditParametersRegistry parameters = new BanditParametersRegistry(mock(PolicyClient.class), meters);
    final RoutingProperties props = new RoutingProperties(List.of(), "v", Map.of(
            "g-cost", new RoutingProperties.ModelGroup("bandit", List.of(new RoutingProperties.Candidate("v", "cheap", 1),
                    new RoutingProperties.Candidate("v", "dear", 1)), null, null, null, null, null, "cost"),
            "g-bal", new RoutingProperties.ModelGroup("bandit", List.of(new RoutingProperties.Candidate("v", "cheap", 1),
                    new RoutingProperties.Candidate("w", "other", 1))),
            "g-static", new RoutingProperties.ModelGroup("weighted-random", List.of(
                    new RoutingProperties.Candidate("v", "cheap", 1)))));

    @SuppressWarnings("unchecked")
    static <T> ObjectProvider<T> of(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    DirectRequestLearning learning(String mode) {
        return new DirectRequestLearning(mode, of(props), of(parameters), of(reporter), of(sampler), of(registry), meters);
    }

    static final DirectObservationScope SCOPE = new DirectObservationScope("tenant-1", "chat", 1000);

    static RoutingOutcome.Capture served(String arm) {
        RoutingOutcome.Capture c = new RoutingOutcome.Capture();
        c.record(new RoutingOutcome(null, System.currentTimeMillis(), arm, "priority", null, null, List.of(arm)));
        return c;
    }

    static ChatCompletionResponse answer() {
        return new ChatCompletionResponse("id", "chat.completion", 0L, "cheap",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), new Usage(1000, 200, 1200));
    }

    @Test
    void offIsTheDefaultAndLearnsNothing() {
        DirectRequestLearning off = learning("");
        assertThat(off.enabled()).isFalse();
        off.observe(SCOPE, served("v:cheap"), answer(), true, false);
        assertThat(sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-cost"))).isEmpty();
        verifyNoInteractions(reporter);
    }

    @Test
    void observeTeachesEveryBanditGroupContainingTheServedModelAndOnlyThem() {
        DirectRequestLearning on = learning("observe");
        on.observe(SCOPE, served("v:cheap"), answer(), true, false);
        // the cost group: the served model's estimate moved; its sibling was NOT discounted (no choice was made)
        Map<String, double[]> cost = sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-cost"));
        assertThat(cost).containsOnlyKeys("v:cheap");
        assertThat(cost.get("v:cheap")[0]).isEqualTo(1.0);
        // the balanced group: one completion reward, marked direct, under the request's tenant:task key, for the served arm
        ArgumentCaptor<RoutingOutcome> o = ArgumentCaptor.forClass(RoutingOutcome.class);
        // A3: the reward is priced with the admitted snapshot (here the live one, no admitted snapshot was recorded)
        verify(reporter).reportAsync(o.capture(), anyLong(), eq("cheap"), any(Usage.class), eq("stop"), isNull(),
                eq(registry.snapshot()));
        assertThat(o.getValue().provenance()).isEqualTo("direct");
        assertThat(o.getValue().strategy()).isEqualTo("direct");
        assertThat(o.getValue().samplingKey()).isEqualTo(parameters.samplingKey("tenant-1", "chat"));
        assertThat(o.getValue().armId()).isEqualTo("v:cheap");
        assertThat(o.getValue().candidateArms()).containsExactly("v:cheap", "w:other");
        assertThat(o.getValue().decisionId()).isNotNull();
        assertThat(meters.counter("gateway.bandit.direct_observations", "kind", "completion").count()).isEqualTo(1.0);
    }

    @Test
    void aModelInNoBanditGroupTeachesNothingAndAForeignDeploymentTeachesTheBalancedGroupNothing() {
        DirectRequestLearning on = learning("observe");
        on.observe(SCOPE, served("v:unlisted"), answer(), true, false);
        verifyNoInteractions(reporter);
        // the same model behind another provider is no group's member: no learner reward, no cost observation
        on.observe(SCOPE, served("x:cheap"), answer(), true, false);
        verify(reporter, never()).reportAsync(any(), anyLong(), any(), any(), any(), any(), any());
        verify(reporter, never()).reportAsync(any(), anyLong(), any(), any(), any(), any());
        assertThat(sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-cost"))).isEmpty();
    }

    @Test
    void aFailedDirectCallLowersTheModelsSuccessAndPostsAFailure() {
        DirectRequestLearning on = learning("observe");
        on.observe(SCOPE, served("v:cheap"), null, false, true);
        assertThat(sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-cost")).get("v:cheap")[2]).isLessThan(0.9);
        verify(reporter).reportFailure(any(RoutingOutcome.class));
    }

    /** A provider that reports no usage (a stream from a row without the streamUsage quirk) still completed the call. */
    @Test
    void f3_aDirectAnswerWithoutUsageStillTeachesReliability() {
        DirectRequestLearning on = learning("observe");
        on.observe(SCOPE, served("v:cheap"), null, false, true);   // one failure
        ChatCompletionResponse noUsage = new ChatCompletionResponse("id", "chat.completion", 0L, "cheap",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")), null);
        for (int i = 0; i < 20; i++) {
            on.observe(SCOPE, served("v:cheap"), noUsage, true, false);
        }
        double[] s = sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-cost")).get("v:cheap");
        assertThat(s[0]).as("no cost observation without usage").isZero();
        assertThat(s[2]).as("twenty completions outweigh one failure, as they did").isGreaterThan(0.9);
    }

    /** F2 (review 17 Oct 2026): a cost group with the same model behind two providers has two members. */
    @Test
    void f2_theSameModelBehindTwoProvidersIsTwoArmsAndAFailureOnOneLeavesTheOther() {
        RoutingProperties two = new RoutingProperties(List.of(), "v", Map.of(
                "g-two", new RoutingProperties.ModelGroup("bandit", List.of(new RoutingProperties.Candidate("v", "cheap", 1),
                        new RoutingProperties.Candidate("x", "cheap", 1)), null, null, null, null, null, "cost")));
        DirectRequestLearning on = new DirectRequestLearning("observe", of(two), of(parameters), of(reporter), of(sampler),
                of(registry), meters);
        for (int i = 0; i < 5; i++) {
            on.observe(SCOPE, served("v:cheap"), null, false, true);
        }
        on.observe(SCOPE, served("x:cheap"), answer(), true, false);
        on.observe(SCOPE, served("y:cheap"), answer(), true, false);   // an unrelated provider of the same model
        Map<String, double[]> s = sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-two"));
        assertThat(s).containsOnlyKeys("v:cheap", "x:cheap");
        assertThat(s.get("v:cheap")[2]).as("the failing deployment").isLessThan(0.8);
        assertThat(s.get("x:cheap")[2]).as("the healthy one is untouched by its sibling's failures").isGreaterThan(0.9);
        assertThat(s.get("x:cheap")[0]).isEqualTo(1.0);
        assertThat(s.get("v:cheap")[0]).isZero();
    }

    /**
     * R1 (review 17 Oct 2026): the observation is priced with the request's ADMITTED snapshot. Here the registry changed
     * after admission (the live row swapped cheap's input and output prices); the realised-to-estimate ratio must be the
     * admitted configuration's, not a re-normalisation of old usage under newer metadata.
     */
    @Test
    void r1_aDirectObservationIsPricedWithTheRequestsAdmittedSnapshotNotTheLiveRegistry() {
        DirectRequestLearning on = learning("observe");
        ModelRegistry admitted = TestRegistries.ofPricing(new PricingProperties(Map.of(
                "cheap", new PricingProperties.ModelRate(new BigDecimal("0.002"), new BigDecimal("0.00025")),
                "dear", new PricingProperties.ModelRate(new BigDecimal("0.001"), new BigDecimal("0.005")))));
        RoutingOutcome.Capture c = served("v:cheap");
        c.pricingSnapshot(admitted.snapshot());
        on.observe(SCOPE, c, answer(), true, false);   // usage 1000 prompt + 200 completion, estimated at 1000 tokens
        double[] st = sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-cost")).get("v:cheap");
        double admittedRatio = Math.log((1000 * 0.002 + 200 * 0.00025) / (1000 * 0.002 + 256 * 0.00025));
        double liveRatio = Math.log((1000 * 0.00025 + 200 * 0.002) / (1000 * 0.00025 + 256 * 0.002));
        // the snapshot reads the posterior selection uses (finding CS): with this arm the scope's only evidence, the
        // pooled prior is its own log-ratio and the centre is exactly that ratio - the admitted one, not the live one
        assertThat(st[1]).isCloseTo(admittedRatio, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(Math.abs(st[1] - liveRatio)).isGreaterThan(0.01);
    }

    @Test
    void anUnknownModeRefusesTheBoot() {
        assertThatThrownBy(() -> DirectRequestLearning.parse("learn"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("off or observe");
        assertThat(DirectRequestLearning.parse(" Observe ")).isEqualTo(DirectRequestLearning.Mode.OBSERVE);
    }
}
