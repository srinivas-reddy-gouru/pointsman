package io.illg.gateway.routing;

import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.registry.TestRegistries;
import io.illg.gateway.routing.bandit.BanditParameters;
import io.illg.gateway.routing.bandit.BanditParametersRegistry;
import io.illg.gateway.routing.bandit.LearnedWeightsAdvisor;
import io.illg.gateway.routing.bandit.PolicyClient;
import io.illg.gateway.routing.bandit.ThompsonSampling.Beta;
import io.illg.gateway.routing.strategy.PriorityStrategy;
import io.illg.gateway.routing.strategy.RoutingStrategyRegistry;
import io.illg.gateway.routing.strategy.WeightedRandomStrategy;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * R5 acceptance 5–7 at the router seam: the degradation ladder end-to-end (learned →
 * gate-fail-static → learner-down-static, each with the right provenance), and the protected
 * invariant — a group WITHOUT the flag routes exactly as before (null provenance, static
 * weights, no advisor consultation observable).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LearnedWeightsRouterTest {

    private static final String ARM_A = "openai:gpt-4o-mini";
    private static final String KEY = "_anon:chat";

    @org.junit.jupiter.api.BeforeEach
    void tenantInMdc() {
        // The router derives the advisor's sampling key from the MDC tenant (as production's
        // RequestCorrelationFilter sets it); a bare fixture must set it explicitly.
        org.slf4j.MDC.put(io.illg.gateway.observability.RequestCorrelationFilter.MDC_TENANT_ID, "_anon");
    }

    @org.junit.jupiter.api.AfterEach
    void clearMdc() {
        org.slf4j.MDC.clear();
    }

    @Mock io.illg.gateway.routing.LlmProvider openAiProvider;
    @Mock io.illg.gateway.routing.LlmProvider anthropicProvider;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BanditParametersRegistry parameters =
            new BanditParametersRegistry(mock(PolicyClient.class), meters);

    private ModelRouter router(boolean flagged) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup(
                "weighted-random",
                List.of(new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                        new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)),
                null, null, null, flagged ? Boolean.TRUE : null);
        RoutingProperties routing = new RoutingProperties(List.of(), "openai", Map.of("chat-wr", group));
        CandidateResolver resolver = new CandidateResolver(routing, new WhenExpressionEvaluator());
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        return new ModelRouter(List.of(openAiProvider, anthropicProvider), model -> "openai",
                CircuitBreakerRegistry.ofDefaults(),
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                TestRegistries.ofProviders(new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2")),
                TestRegistries.aliasResolver(new ModelAliasProperties(Map.of())),
                resolver,
                new RoutingStrategyRegistry(
                        List.of(new PriorityStrategy(), new WeightedRandomStrategy()), "priority"),
                new DeploymentRegistry(), new RouteFilterChain(List.of(), ""),
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")),
                new CooldownCache(Optional.empty(), 5), null, null,
                new LearnedWeightsAdvisor(parameters, meters, 30),
                TestLadders.ladder(resolver));
    }

    private RoutingOutcome serve(ModelRouter router) {
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        router.complete(new ChatCompletionRequest("chat-wr",
                List.of(new ChatMessage("user", "Hello")), null, null, false), Map.of(), capture);
        return capture.get();
    }

    @Test
    void theDegradationLadderEndToEnd() {
        ModelRouter router = router(true);

        // Rung 3: learner down (no snapshot) → static weights, attributed static_weights.
        assertThat(serve(router).provenance()).isEqualTo("static_weights");

        // Rung 2: learner up but not confident (arm B below the gate) → static.
        parameters.swap(new BanditParameters(1, Map.of(KEY, Map.of(
                ARM_A, new Beta(90, 10),
                "anthropic:claude-haiku-4-5", new Beta(3, 3))), System.currentTimeMillis()));
        assertThat(serve(router).provenance()).isEqualTo("static_weights");

        // Rung 1: confident (both arms ≥ 30 pulls) → learned weights, attributed.
        parameters.swap(new BanditParameters(2, Map.of(KEY, Map.of(
                ARM_A, new Beta(90, 10),
                "anthropic:claude-haiku-4-5", new Beta(12, 20))), System.currentTimeMillis()));
        RoutingOutcome learned = serve(router);
        assertThat(learned.provenance()).isEqualTo("learned_weights");
        // Learned-weights decisions are NOT bandit decisions: weighted-random ids stay
        // non-rewardable (no spurious /policy/reward), exactly like static weighted-random.
        assertThat(learned.decisionId()).isNull();
    }

    @Test
    void learnedWeightsShiftTrafficTowardTheBetterPosterior() {
        ModelRouter router = router(true);
        parameters.swap(new BanditParameters(2, Map.of(KEY, Map.of(
                ARM_A, new Beta(95, 5),                              // mean 0.95
                "anthropic:claude-haiku-4-5", new Beta(35, 35))),    // mean 0.50
                System.currentTimeMillis()));

        int aServed = 0;
        int n = 600;
        for (int i = 0; i < n; i++) {
            if (ARM_A.equals(serve(router).armId())) {
                aServed++;
            }
        }
        // weights ≈ 655 : 345 — A dominates but B keeps its share (gentle, not winner-take-all).
        assertThat(aServed / (double) n).isBetween(0.58, 0.73);
        assertThat(n - aServed).isGreaterThan(100);
    }

    @Test
    void aGroupWithoutTheFlagRoutesExactlyAsBefore() {
        ModelRouter router = router(false);
        parameters.swap(new BanditParameters(2, Map.of(KEY, Map.of(
                ARM_A, new Beta(999, 1),
                "anthropic:claude-haiku-4-5", new Beta(50, 50))), System.currentTimeMillis()));

        int aServed = 0;
        int n = 400;
        for (int i = 0; i < n; i++) {
            RoutingOutcome o = serve(router);
            assertThat(o.provenance()).isNull();          // pre-R5 shape: no advisor attribution
            if (ARM_A.equals(o.armId())) {
                aServed++;
            }
        }
        // Static 1:1 weights, UNTOUCHED by the (confident!) posteriors: ≈ 50/50 split.
        assertThat(aServed / (double) n).isBetween(0.4, 0.6);
        // And the advisor was never consulted for this group: both mode counters (registered
        // at construction) stay at ZERO — no learned, no static-fallback attribution.
        assertThat(meters.get("gateway.learned_weights.decisions").tag("mode", "learned")
                .counter().count()).isZero();
        assertThat(meters.get("gateway.learned_weights.decisions").tag("mode", "static")
                .counter().count()).isZero();
    }

    private static ChatCompletionResponse response(String model) {
        return new ChatCompletionResponse("id-test", "chat.completion", 1700000000L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Hi"), "stop")),
                new Usage(10, 5, 15));
    }
}
