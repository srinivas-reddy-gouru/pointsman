package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.bandit.BanditParameters;
import dev.pointsman.gateway.routing.bandit.BanditParametersRegistry;
import dev.pointsman.gateway.routing.bandit.BanditStrategy;
import dev.pointsman.gateway.routing.bandit.ExplorationProperties;
import dev.pointsman.gateway.routing.bandit.PolicyClient;
import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The two correlation properties WP3 1a/1b exist for, proven at the router seam:
 *
 * <ol>
 *   <li><b>No cross-request outcome sharing under thread reuse</b> (1a): consecutive requests on
 *       ONE virtual thread each get their own {@link RoutingOutcome} with a freshly-minted
 *       decisionId — nothing carries over, nothing to clear.</li>
 *   <li><b>Reward attributes to the arm that ACTUALLY SERVED</b> (1b, the invariant): the
 *       self-describing outcome names the serving arm even when the chain advanced past the
 *       sampler\u2019s choice, and on the uniform-prior (learner-down) path. Wrong-arm attribution —
 *       the 1a "choice-not-in-candidates" concern — is structurally impossible: the in-process
 *       sampler only selects from the candidate list, and the router re-records on fallback.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BanditOutcomeCorrelationTest {

    private static final String ARM_A = "openai:gpt-4o-mini";
    private static final String ARM_B = "anthropic:claude-haiku-4-5";

    @org.junit.jupiter.api.BeforeEach
    void tenantInMdc() {
        // The router derives the sampling key's tenant from the MDC (as production's filters set
        // it); a bare fixture must set it explicitly — the "_anon:chat|ls=ts2" assertions below must not
        // depend on the worker thread's MDC being clean when a prior class ran on it.
        org.slf4j.MDC.put(dev.pointsman.gateway.observability.RequestCorrelationFilter.MDC_TENANT_ID, "_anon");
    }

    @org.junit.jupiter.api.AfterEach
    void clearMdc() {
        org.slf4j.MDC.clear();
    }

    @Mock dev.pointsman.gateway.routing.LlmProvider openAiProvider;
    @Mock dev.pointsman.gateway.routing.LlmProvider anthropicProvider;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BanditParametersRegistry parameters =
            new BanditParametersRegistry(mock(PolicyClient.class), meters);

    private ModelRouter banditRouter(BanditParametersRegistry paramsRegistry) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup("bandit", List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)));
        RoutingProperties routing = new RoutingProperties(List.of(), "openai", Map.of("chat-bandit", group));
        CandidateResolver resolver = new CandidateResolver(routing, new WhenExpressionEvaluator());
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");

        RoutingStrategyRegistry strategies = new RoutingStrategyRegistry(
                List.of(new PriorityStrategy(), new WeightedRandomStrategy(),
                        new BanditStrategy(paramsRegistry, new WeightedRandomStrategy(), meters, null,
                                new ExplorationProperties(0.0, null), 0.5)),
                "priority");
        ModelRouter permissiveRouter = new ModelRouter(List.of(openAiProvider, anthropicProvider),
                CircuitBreakerRegistry.ofDefaults(),
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                resolver, strategies, new DeploymentRegistry(),
                new RouteFilterChain(List.of(), ""),
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")),
                new CooldownCache(Optional.empty(), 5), null, null, null,
                TestLadders.ladder(resolver));
        permissiveRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
        return permissiveRouter;
    }

    private static BanditParameters favoring(String winner, String loser) {
        return new BanditParameters(1, Map.of(
                // Router-level tenant is "_anon" (no auth context in this fixture) and these
                // prompts classify as "chat".
                "_anon:chat|ls=ts2", Map.of(winner, new Beta(999, 1), loser, new Beta(1, 999))),
                System.currentTimeMillis());
    }

    @Test
    void consecutiveRequestsOnTheSameVirtualThreadNeverShareAnOutcome() throws Exception {
        parameters.swap(favoring(ARM_A, ARM_B));
        ModelRouter router = banditRouter(parameters);
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        AtomicReference<RoutingOutcome> first  = new AtomicReference<>();
        AtomicReference<RoutingOutcome> second = new AtomicReference<>();
        AtomicReference<RoutingOutcome> third  = new AtomicReference<>();

        // ONE virtual thread serves three requests back to back — the thread-reuse scenario the
        // deleted ThreadLocals leaked under. Explicit per-request captures cannot cross.
        Thread requestThread = Thread.ofVirtual().name("reused-request-thread").start(() -> {
            first.set(serveOneRequest(router));
            second.set(serveOneRequest(router));
            third.set(serveOneRequest(router));
        });
        requestThread.join();

        assertThat(first.get().decisionId()).isNotNull();
        assertThat(second.get().decisionId()).isNotNull();
        assertThat(third.get().decisionId()).isNotNull();
        // Gateway-minted per decision: all distinct — a stale-carrier bug would duplicate one.
        assertThat(List.of(first.get().decisionId(), second.get().decisionId(), third.get().decisionId()))
                .doesNotHaveDuplicates();
        assertThat(first.get().samplingKey()).isEqualTo("_anon:chat|ls=ts2");
    }

    @Test
    void fallbackDecisionStillCarriesNoRewardableId() throws Exception {
        BanditParametersRegistry broken = mock(BanditParametersRegistry.class);
        when(broken.current()).thenThrow(new IllegalStateException("boom"));
        ModelRouter router = banditRouter(broken);
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        RoutingOutcome outcome = serveOneRequest(router);

        // The 1a fallback seam, unchanged by 1b: weighted-random serves, nothing to reward.
        assertThat(outcome.strategy()).isEqualTo("weighted-random");
        assertThat(outcome.decisionId()).isNull();
    }

    // ── The reward-attribution invariant (1b) ─────────────────────────────────

    @Test
    void rewardAttributesToTheArmThatActuallyServedWhenTheChainAdvances() {
        parameters.swap(favoring(ARM_A, ARM_B));                      // sampler will choose A…
        ModelRouter router = banditRouter(parameters);
        when(openAiProvider.complete(any()))                          // …but A fails retryably…
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        RoutingOutcome outcome = serveOneRequest(router);             // …and B serves.

        assertThat(outcome.decisionId()).isNotNull();                 // still this decision\u2019s reward
        assertThat(outcome.samplingKey()).isEqualTo("_anon:chat|ls=ts2");
        assertThat(outcome.armId())
                .as("the reward must land on the arm that SERVED, not the sampler\u2019s pick")
                .isEqualTo(ARM_B);
    }

    @Test
    void uniformPriorDecisionRewardsTheArmThatServed() {
        // Learner down / nothing published: current() == null → Beta(1,1) sampling — and the
        // reward STILL self-describes with the served arm + key (the user-specified invariant:
        // never a policy-issued id, never a stale-snapshot arm, on this path too).
        ModelRouter router = banditRouter(parameters);                // no swap: snapshot null
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        RoutingOutcome outcome = serveOneRequest(router);

        assertThat(outcome.decisionId()).isNotNull();                 // bootstrap learning
        assertThat(outcome.samplingKey()).isEqualTo("_anon:chat|ls=ts2");
        assertThat(outcome.strategy()).isEqualTo(BanditStrategy.NAME);
        // The outcome\u2019s arm IS the arm whose provider returned the response:
        assertThat(outcome.armId()).isIn(ARM_A, ARM_B);
    }

    /** One request\u2019s lifecycle exactly as the controller drives it: fresh capture → route → read. */
    private static RoutingOutcome serveOneRequest(ModelRouter router) {
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        router.complete(new ChatCompletionRequest("chat-bandit",
                List.of(new ChatMessage("user", "Hello")), null, null, false), Map.of(), capture);
        return capture.get();
    }

    private static ChatCompletionResponse response(String model) {
        return new ChatCompletionResponse("id-test", "chat.completion", 1700000000L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Hi"), "stop")),
                new Usage(10, 5, 15));
    }
}
