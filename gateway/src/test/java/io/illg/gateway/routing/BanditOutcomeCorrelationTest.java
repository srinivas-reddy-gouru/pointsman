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
import io.illg.gateway.routing.bandit.BanditStrategy;
import io.illg.gateway.routing.bandit.PolicyClient;
import io.illg.gateway.routing.bandit.PolicyDecideResponse;
import io.illg.gateway.routing.strategy.PriorityStrategy;
import io.illg.gateway.routing.strategy.RoutingStrategyRegistry;
import io.illg.gateway.routing.strategy.WeightedRandomStrategy;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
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
 * THE test this slice exists for: routing↔reward correlation survives thread reuse — provably.
 *
 * <p>The old mechanism (two static ThreadLocals in {@code BanditStrategy}, set at selection, read
 * by the controller, cleared by hand) leaked across requests if a clear was ever missed: request B
 * running on request A's thread would read A's {@code decision_id} and report A's reward again
 * with B's latency. This test runs consecutive requests <b>on one explicitly-created virtual
 * thread</b> — the exact reuse scenario — and proves each request's {@link RoutingOutcome.Capture}
 * carries only its own decision:
 *
 * <ol>
 *   <li>request 1 (policy up, d-1) → outcome d-1;</li>
 *   <li>request 2, same thread (policy DOWN → silent fallback) → outcome carries <b>no</b>
 *       decisionId — under the ThreadLocal mechanism with a missed clear, THIS is where d-1
 *       would have leaked and produced a spurious duplicate reward;</li>
 *   <li>request 3, same thread (policy up, d-2) → outcome d-2, not d-1 — no carry-over in
 *       either direction.</li>
 * </ol>
 *
 * There is nothing left to clear: the capture is created per request and dies with it.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BanditOutcomeCorrelationTest {

    @Mock io.illg.gateway.routing.LlmProvider openAiProvider;
    @Mock io.illg.gateway.routing.LlmProvider anthropicProvider;

    private final PolicyClient policyClient = mock(PolicyClient.class);

    private ModelRouter banditRouter() {
        // A chat-bandit group whose strategy is the REAL BanditStrategy over a mocked PolicyClient —
        // the same shape ModelRouterGroupTest uses, with the bandit in the strategy ladder.
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup("bandit", List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)));
        RoutingProperties routing = new RoutingProperties(List.of(), "openai", Map.of("chat-bandit", group));
        CandidateResolver resolver = new CandidateResolver(routing, new WhenExpressionEvaluator());
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        RoutingStrategyRegistry strategies = new RoutingStrategyRegistry(
                List.of(new PriorityStrategy(), new WeightedRandomStrategy(),
                        new BanditStrategy(policyClient, new WeightedRandomStrategy())),
                "priority");
        return new ModelRouter(List.of(openAiProvider, anthropicProvider), model -> "openai",
                CircuitBreakerRegistry.ofDefaults(),
                RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                TestRegistries.ofProviders(new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2")),
                TestRegistries.aliasResolver(new ModelAliasProperties(Map.of())),
                resolver, strategies, new DeploymentRegistry(),
                new RouteFilterChain(List.of(), ""),
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")),
                new CooldownCache(Optional.empty(), 5), null);
    }

    @Test
    void consecutiveRequestsOnTheSameVirtualThreadNeverShareAnOutcome() throws Exception {
        ModelRouter router = banditRouter();

        // Policy service scripted per call: d-1 → DOWN → d-2 (the stale-leak gauntlet).
        when(policyClient.decide(any()))
                .thenReturn(Optional.of(new PolicyDecideResponse("d-1", "openai:gpt-4o-mini", Map.of(), false)))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new PolicyDecideResponse("d-2", "openai:gpt-4o-mini", Map.of(), false)));

        AtomicReference<RoutingOutcome> first  = new AtomicReference<>();
        AtomicReference<RoutingOutcome> second = new AtomicReference<>();
        AtomicReference<RoutingOutcome> third  = new AtomicReference<>();

        // ONE virtual thread serves all three requests back to back — the exact thread-reuse
        // scenario under which a missed ThreadLocal clear leaked the previous request's decision.
        Thread requestThread = Thread.ofVirtual().name("reused-request-thread").start(() -> {
            first.set(serveOneRequest(router));    // policy up   → d-1
            second.set(serveOneRequest(router));   // policy DOWN → fallback, nothing to reward
            third.set(serveOneRequest(router));    // policy up   → d-2
        });
        requestThread.join();

        // Request 1: its own decision, reward-correlatable.
        assertThat(first.get()).isNotNull();
        assertThat(first.get().decisionId()).isEqualTo("d-1");
        assertThat(first.get().strategy()).isEqualTo(BanditStrategy.NAME);

        // Request 2: fell back — and provably did NOT inherit d-1 from the thread. Under the old
        // mechanism, a missed clear made exactly this request re-report d-1 with its own latency.
        assertThat(second.get()).isNotNull();
        assertThat(second.get().decisionId())
                .as("a fallback-served request must carry NO decisionId — d-1 leaking here is the stale-ThreadLocal bug")
                .isNull();
        assertThat(second.get().strategy()).isEqualTo("weighted-random");   // wired for 1c attribution

        // Request 3: its own fresh decision — no residue in either direction.
        assertThat(third.get().decisionId()).isEqualTo("d-2");

        // Each request produced its own carrier: no shared object, no shared thread state.
        assertThat(first.get()).isNotSameAs(second.get()).isNotSameAs(third.get());
    }

    /** One request's lifecycle exactly as the controller drives it: fresh capture → route → read. */
    private static RoutingOutcome serveOneRequest(ModelRouter router) {
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();   // per-request, controller-owned
        router.complete(new ChatCompletionRequest("chat-bandit",
                List.of(new ChatMessage("user", "Hello")), null, null, false), Map.of(), capture);
        return capture.get();                                            // what reportReward reads
    }

    private static ChatCompletionResponse response(String model) {
        return new ChatCompletionResponse("id-test", "chat.completion", 1700000000L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Hi"), "stop")),
                new Usage(10, 5, 15));
    }
}
