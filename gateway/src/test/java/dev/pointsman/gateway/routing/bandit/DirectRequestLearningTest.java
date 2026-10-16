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
        assertThat(cost).containsOnlyKeys("cheap");
        assertThat(cost.get("cheap")[0]).isEqualTo(1.0);
        // the balanced group: one completion reward, marked direct, under the request's tenant:task key, for the served arm
        ArgumentCaptor<RoutingOutcome> o = ArgumentCaptor.forClass(RoutingOutcome.class);
        verify(reporter).reportAsync(o.capture(), anyLong(), eq("cheap"), any(Usage.class), eq("stop"), isNull());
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
        verify(reporter, never()).reportAsync(any(), anyLong(), any(), any(), any(), any());
        assertThat(sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-cost"))).isEmpty();
    }

    @Test
    void aFailedDirectCallLowersTheModelsSuccessAndPostsAFailure() {
        DirectRequestLearning on = learning("observe");
        on.observe(SCOPE, served("v:cheap"), null, false, true);
        assertThat(sampler.snapshotOf(CostObjectiveScope.scopeOf("tenant-1", "g-cost")).get("cheap")[2]).isLessThan(0.9);
        verify(reporter).reportFailure(any(RoutingOutcome.class));
    }

    @Test
    void anUnknownModeRefusesTheBoot() {
        assertThatThrownBy(() -> DirectRequestLearning.parse("learn"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("off or observe");
        assertThat(DirectRequestLearning.parse(" Observe ")).isEqualTo(DirectRequestLearning.Mode.OBSERVE);
    }
}
