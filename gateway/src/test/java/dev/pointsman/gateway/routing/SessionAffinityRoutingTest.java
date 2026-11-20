package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.RoundRobinStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.tenancy.PricingProperties;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Session affinity: a multi-turn conversation stays on one provider so the PROVIDER's prompt cache
 * can actually hit.
 *
 * <p>Affinity is a wrapper, not a strategy. It answers a different question from selection - not
 * "which candidate is best" but "does this conversation already have one" - so it composes with
 * every rung: affinity plus bandit, affinity plus latency, affinity plus cost. The group here uses
 * {@code round-robin} precisely because it is the most hostile possible partner: left alone it
 * alternates every request, so any turn that does NOT alternate is affinity and nothing else.
 *
 * <p>The two that matter are {@link #M_A_SECOND_TURN_KEEPS_THE_FIRST_TURNS_PROVIDER} and its
 * inverse {@link #M_A_COOLED_PIN_IS_NOT_SELECTED}. The inverse is the important one: it would be
 * easy to make affinity work by weakening the health filter, and a sticky router that keeps sending
 * traffic to a rate-limited provider is a much worse bug than the cold cache it set out to fix.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SessionAffinityRoutingTest {

    @Mock LlmProvider openAiProvider;
    @Mock LlmProvider anthropicProvider;

    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
    private final DeploymentRegistry deployments = new DeploymentRegistry();
    private final CooldownCache cooldown = new CooldownCache(Optional.empty(), 5);
    private final SessionAffinity affinity = new SessionAffinity();

    /**
     * M-A-SECOND-TURN-KEEPS-THE-FIRST-TURNS-PROVIDER. The whole feature, and the assertion that
     * fails before the wrapper exists.
     *
     * <p>Round-robin alone alternates: turn one openai, turn two anthropic, and the provider-side
     * prefix is cold on both. With affinity, turn two goes back to openai and the prefix is warm.
     */
    @Test
    void M_A_SECOND_TURN_KEEPS_THE_FIRST_TURNS_PROVIDER() {
        ModelRouter router = router(true);
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        assertThat(servedBy(router, turnOne())).isEqualTo("gpt-4o-mini");
        assertThat(servedBy(router, turnTwo())).isEqualTo("gpt-4o-mini");
        assertThat(servedBy(router, turnThree())).isEqualTo("gpt-4o-mini");
    }

    /**
     * M-A-COOLED-PIN-IS-NOT-SELECTED. The inverse, and the one that keeps the feature safe.
     *
     * <p>Affinity operates on the ALREADY FILTERED candidate set, so a pinned provider that the
     * health filter removed - cooled, breaker open, capability-filtered, over its model-keyed rule -
     * simply is not there to be kept. Affinity yields and the strategy serves elsewhere. A cache
     * miss is the correct price; hammering a rate-limited provider is not.
     */
    @Test
    void M_A_COOLED_PIN_IS_NOT_SELECTED() {
        ModelRouter router = router(true);
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        assertThat(servedBy(router, turnOne())).isEqualTo("gpt-4o-mini");   // pinned to openai
        cooldown.cooldown("openai:gpt-4o-mini");                            // the vendor said no

        assertThat(servedBy(router, turnTwo())).isEqualTo("claude-haiku-4-5");
    }

    /**
     * M-A-GROUP-WITHOUT-AFFINITY-IS-UNCHANGED. The property every phase of the pool arc held by
     * construction, held here too: a group that has not opted in alternates exactly as it did
     * before this component existed.
     */
    @Test
    void M_A_GROUP_WITHOUT_AFFINITY_IS_UNCHANGED() {
        ModelRouter router = router(false);
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        assertThat(servedBy(router, turnOne())).isEqualTo("gpt-4o-mini");
        assertThat(servedBy(router, turnTwo())).isEqualTo("claude-haiku-4-5");
        assertThat(servedBy(router, turnThree())).isEqualTo("gpt-4o-mini");
    }

    /**
     * M-AN-OPENING-TURN-FALLS-THROUGH. A single-turn request has no prior conversation and no
     * session id, so there is nothing to keep and the configured strategy simply decides. This is
     * the COMMON case, and it must be the ordinary path rather than an error path - two opening
     * turns from two different conversations still alternate.
     */
    @Test
    void M_AN_OPENING_TURN_FALLS_THROUGH() {
        ModelRouter router = router(true);
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        assertThat(servedBy(router, opening("first question"))).isEqualTo("gpt-4o-mini");
        assertThat(servedBy(router, opening("unrelated question"))).isEqualTo("claude-haiku-4-5");
    }

    /**
     * M-THE-PIN-FOLLOWS-THE-ARM-THAT-SERVED. Turn one's first rung 429s and anthropic serves. The
     * warm prefix is therefore on ANTHROPIC, so that is what turn two must keep - pinning the arm
     * the strategy DECIDED would send turn two to a provider with a cold cache and, having just
     * been cooled, no capacity either.
     */
    @Test
    void M_THE_PIN_FOLLOWS_THE_ARM_THAT_SERVED() {
        ModelRouter router = router(true);
        when(openAiProvider.complete(any()))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(any())).thenReturn(response("claude-haiku-4-5"));

        assertThat(servedBy(router, turnOne())).isEqualTo("claude-haiku-4-5");   // fell over

        cooldown.clearAll();                     // the 429 window passes; openai is a candidate again
        assertThat(servedBy(router, turnTwo())).isEqualTo("claude-haiku-4-5");   // stays where it served
    }

    /**
     * M-A-PINNED-DECISION-IS-NOT-A-BANDIT-DECISION. A pinned request is not a free choice: the
     * sampler never ran, so there is no sampled arm and no sampler probability. The decision is
     * labelled {@code session-affinity}, which is not a learning strategy, so
     * {@code RoutingOutcome.from} maps its id to null and no reward is reported - the same
     * treatment {@code family-preference} has always had, and the same reason.
     */
    @Test
    void M_A_PINNED_DECISION_IS_NOT_A_BANDIT_DECISION() {
        ModelRouter router = router(true);
        when(openAiProvider.complete(any())).thenReturn(response("gpt-4o-mini"));

        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();
        router.complete(turnOne(), Map.of(), capture);
        router.complete(turnTwo(), Map.of(), capture);

        assertThat(capture.get().strategy()).isEqualTo("session-affinity");
        assertThat(capture.get().decisionId()).isNull();       // nothing to correlate a reward to
        assertThat(capture.get().samplingKey()).isNull();       // no key was sampled under
    }

    // -- fixtures ---------------------------------------------------------------

    private String servedBy(ModelRouter router, ChatCompletionRequest request) {
        return router.complete(request, Map.of(), new RoutingOutcome.Capture()).model();
    }

    private static ChatCompletionRequest opening(String text) {
        return new ChatCompletionRequest("chat-smart",
                List.of(new ChatMessage("user", text)), null, null, false);
    }

    private static ChatCompletionRequest turnOne() {
        return opening("explain consistent hashing");
    }

    private static ChatCompletionRequest turnTwo() {
        return new ChatCompletionRequest("chat-smart", List.of(
                new ChatMessage("user", "explain consistent hashing"),
                new ChatMessage("assistant", "It maps keys onto a ring."),
                new ChatMessage("user", "what about rebalancing?")), null, null, false);
    }

    private static ChatCompletionRequest turnThree() {
        return new ChatCompletionRequest("chat-smart", List.of(
                new ChatMessage("user", "explain consistent hashing"),
                new ChatMessage("assistant", "It maps keys onto a ring."),
                new ChatMessage("user", "what about rebalancing?"),
                new ChatMessage("assistant", "Virtual nodes even it out."),
                new ChatMessage("user", "and replication?")), null, null, false);
    }

    private static ChatCompletionResponse response(String model) {
        return new ChatCompletionResponse("id", "chat.completion", 0L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "ok"), "stop")),
                new Usage(10, 5, 15));
    }

    private ModelRouter router(boolean sessionAffinity) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup("round-robin",
                List.of(new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                        new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)),
                null, null, null, null, sessionAffinity);
        RoutingProperties props = new RoutingProperties(List.of(), "openai",
                Map.of("chat-smart", group));
        CandidateResolver resolver = new CandidateResolver(props, new WhenExpressionEvaluator());
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");

        RouteFilterChain chain = new RouteFilterChain(
                List.of(new ConstraintFilter(TestRegistries.catalog(props,
                                new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()),
                                new CatalogProperties(Map.of()))),
                        new HealthFilter(breakers, cooldown,
                                ProviderCredentialPool.deploymentOnly(cooldown))), "");
        ModelRouter router = new ModelRouter(List.of(openAiProvider, anthropicProvider),
                breakers, RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build()),
                resolver, new RoutingStrategyRegistry(List.of(new RoundRobinStrategy()), "round-robin"),
                deployments, chain,
                new ProviderHealthRegistry(new RoutingProperties(List.of(), "openai")), cooldown,
                null, null, null, TestLadders.ladder(resolver, cooldown));
        router.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
        router.setSessionAffinity(affinity);
        return router;
    }
}
