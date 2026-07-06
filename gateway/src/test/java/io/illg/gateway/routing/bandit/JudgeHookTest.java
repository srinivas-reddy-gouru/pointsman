package io.illg.gateway.routing.bandit;

import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.registry.TestRegistries;
import io.illg.gateway.routing.DecisionLogger;
import io.illg.gateway.routing.RoutingOutcome;
import io.illg.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * R3 Layer 4: the judge is a HOOK with a sampling gate, not infrastructure. When a scorer bean
 * exists AND the config enables it AND the gate admits the request, the score joins the
 * composition; disabled (the default — it costs money) the hook is dormant and the component
 * absent. No judge model is built or called anywhere in this repo.
 */
class JudgeHookTest {

    private final PolicyClient policyClient = mock(PolicyClient.class);
    private final DecisionLogger decisionLogger = mock(DecisionLogger.class);
    private RewardReporter reporter;

    private RewardReporter reporter(boolean judgeEnabled, Optional<JudgeScorer> scorer) {
        RewardProperties props = new RewardProperties(2000L, 1.0, null,
                new RewardProperties.Judge(judgeEnabled, 1.0), null);
        reporter = new RewardReporter(
                policyClient,
                new RewardComputer(props),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
                decisionLogger,
                props,
                scorer,
                io.illg.gateway.observability.GatewayTracing.disabled(),
                new SimpleMeterRegistry(),
                100, 1, 1, 1_000, 15, 1_000);
        return reporter;
    }

    @AfterEach
    void shutDown() {
        if (reporter != null) {
            reporter.stop();
        }
    }

    private static RoutingOutcome outcome() {
        return new RoutingOutcome("d-judge", System.currentTimeMillis(), "openai:gpt-4o-mini",
                BanditStrategy.NAME, "t1:chat", BanditStrategy.PROVENANCE_POSTERIOR, null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Double> componentsSentToTheLog() {
        ArgumentCaptor<Map<String, Double>> captor = ArgumentCaptor.forClass(Map.class);
        verify(decisionLogger).recordReward(anyString(), anyDouble(), anyLong(), anyDouble(),
                captor.capture());
        return captor.getValue();
    }

    @Test
    void enabledAndSampledJudgeJoinsTheComposition() {
        reporter(true, Optional.of((model, taskType) -> Optional.of(0.9)));

        reporter.reportAsync(outcome(), 100L, "gpt-4o-mini", new Usage(10, 20, 30), "stop", null);
        reporter.awaitIdle(Duration.ofSeconds(5));

        assertThat(componentsSentToTheLog()).containsEntry("judge", 0.9);
    }

    @Test
    void disabledJudgeStaysDormantEvenWithAScorerPresent() {
        reporter(false, Optional.of((model, taskType) -> Optional.of(0.9)));   // default posture

        reporter.reportAsync(outcome(), 100L, "gpt-4o-mini", new Usage(10, 20, 30), "stop", null);
        reporter.awaitIdle(Duration.ofSeconds(5));

        assertThat(componentsSentToTheLog()).doesNotContainKey("judge");   // absent, never zero
    }
}
