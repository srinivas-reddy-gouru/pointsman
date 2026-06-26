package io.illg.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.ContentPart;
import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.config.CatalogProperties;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.exception.BudgetExceededException;
import io.illg.gateway.exception.ContextWindowExceededException;
import io.illg.gateway.exception.RateLimitException;
import io.illg.gateway.tenancy.BudgetProperties;
import io.illg.gateway.tenancy.ModelBudgetChecker;
import io.illg.gateway.tenancy.PricingProperties;
import io.illg.gateway.tenancy.SpendCounter;
import io.illg.gateway.routing.strategy.PriorityStrategy;
import io.illg.gateway.routing.strategy.RandomStrategy;
import io.illg.gateway.routing.strategy.RoundRobinStrategy;
import io.illg.gateway.routing.strategy.RoutingStrategyRegistry;
import io.illg.gateway.routing.strategy.WeightedRandomStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests the model-group routing path of {@link ModelRouter}: a configured group routes via the
 * strategy ladder over its candidate deployments, falls back through the remaining candidates on a
 * retryable error, and stops on a non-retryable one. The legacy provider-by-rules path is covered by
 * {@link ModelRouterTest}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ModelRouterGroupTest {

    @Mock LlmProvider openAiProvider;
    @Mock LlmProvider anthropicProvider;

    /** Real registry so tests can assert the hot path feeds in-flight + latency. */
    private final DeploymentRegistry registry = new DeploymentRegistry();

    /** Shared breaker registry so tests can open a provider's breaker and assert health filtering. */
    private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();

    /** Catalog marks gpt-4o-mini text-only and claude-haiku-4-5 vision, to exercise the constraint filter. */
    private final ConstraintFilter constraintFilter = new ConstraintFilter(new ModelCatalog(
            new RoutingProperties(List.of(), "openai", Map.of()),
            new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()),
            new CatalogProperties(Map.of(
                    "gpt-4o-mini", new CatalogProperties.ModelMetadata(
                            "openai", "gpt-4o", "economy", null, List.of("text"), 128000, List.of(), List.of()),
                    "claude-haiku-4-5", new CatalogProperties.ModelMetadata(
                            "anthropic", "claude-haiku", "economy", null, List.of("text", "image"), 200000, List.of(), List.of())))));

    private static final ProviderProperties PROPS = new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2");
    private static final ModelAliasResolver NO_OP_RESOLVER = new ModelAliasResolver(new ModelAliasProperties(Map.of()));
    private static final RetryRegistry NO_WAIT_RETRY = RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build());
    private static final RouterStrategy LEGACY = model -> "openai";   // unused on the group path
    private static final RoutingStrategyRegistry STRATEGY_REGISTRY = new RoutingStrategyRegistry(
            List.of(new PriorityStrategy(), new WeightedRandomStrategy(),
                    new RoundRobinStrategy(), new RandomStrategy()),
            "priority");
    private static final io.illg.gateway.routing.WhenExpressionEvaluator NO_OP_WHEN =
            new io.illg.gateway.routing.WhenExpressionEvaluator();
    private static final io.illg.gateway.routing.ProviderHealthRegistry NO_OP_HEALTH =
            new io.illg.gateway.routing.ProviderHealthRegistry(
                    new RoutingProperties(List.of(), "openai"));

    private static final io.illg.gateway.routing.CooldownCache NO_OP_COOLDOWN =
            new io.illg.gateway.routing.CooldownCache(java.util.Optional.empty(), 5);

    /** No per-model budgets → budget-aware filtering is a no-op. */
    private static final ModelBudgetChecker NO_BUDGETS =
            new ModelBudgetChecker(mock(SpendCounter.class), new BudgetProperties(null, Map.of()));

    private ModelRouter groupRouter(String strategy) {
        return groupRouter(strategy, NO_BUDGETS);
    }

    /** Builds a router whose {@code chat-smart} group has the given strategy + two candidates. */
    private ModelRouter groupRouter(String strategy, ModelBudgetChecker budgetChecker) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup(strategy, List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)));
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai", Map.of("chat-smart", group)), NO_OP_WHEN);
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        RouteFilterChain chain = new RouteFilterChain(
                List.of(constraintFilter, new BudgetFilter(budgetChecker),
                        new HealthFilter(breakers, NO_OP_COOLDOWN)), "");
        return new ModelRouter(List.of(openAiProvider, anthropicProvider), LEGACY,
                breakers, NO_WAIT_RETRY, PROPS, NO_OP_RESOLVER,
                resolver, STRATEGY_REGISTRY, registry, chain, NO_OP_HEALTH, NO_OP_COOLDOWN, null);
    }

    @Test
    void priorityRoutesGroupToFirstCandidate() {
        ModelRouter router = groupRouter("priority");
        var openAiReq = request("gpt-4o-mini");                 // candidate model, original messages
        var resp = dummyResponse("gpt-4o-mini");
        when(openAiProvider.complete(openAiReq)).thenReturn(resp);

        assertThat(router.complete(request("chat-smart"))).isSameAs(resp);
        verify(anthropicProvider, never()).complete(any());
    }

    @Test
    void groupFallsBackToNextCandidateOnRetryableError() {
        ModelRouter router = groupRouter("priority");
        var openAiReq = request("gpt-4o-mini");
        var anthropicReq = request("claude-haiku-4-5");
        var resp = dummyResponse("claude-haiku-4-5");
        when(openAiProvider.complete(openAiReq))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(anthropicReq)).thenReturn(resp);

        assertThat(router.complete(request("chat-smart"))).isSameAs(resp);
        verify(anthropicProvider).complete(anthropicReq);
    }

    @Test
    void successfulGroupRouteRecordsLatencyAndReleasesInFlight() {
        ModelRouter router = groupRouter("priority");
        when(openAiProvider.complete(request("gpt-4o-mini"))).thenReturn(dummyResponse("gpt-4o-mini"));

        router.complete(request("chat-smart"));

        assertThat(registry.inFlight("openai:gpt-4o-mini")).isZero();              // slot released
        assertThat(registry.latencyMillis("openai:gpt-4o-mini")).isPresent();      // success → latency
        assertThat(registry.latencyMillis("anthropic:claude-haiku-4-5")).isEmpty();// never called
    }

    @Test
    void failedCandidateReleasesInFlightButRecordsNoLatency() {
        ModelRouter router = groupRouter("priority");
        when(openAiProvider.complete(request("gpt-4o-mini")))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));   // retryable → fall back
        when(anthropicProvider.complete(request("claude-haiku-4-5")))
                .thenReturn(dummyResponse("claude-haiku-4-5"));

        router.complete(request("chat-smart"));

        // The failed candidate releases its slot but must NOT record latency (a fast failure can't look fast).
        assertThat(registry.inFlight("openai:gpt-4o-mini")).isZero();
        assertThat(registry.latencyMillis("openai:gpt-4o-mini")).isEmpty();
        // The fallback that actually served the request does record latency.
        assertThat(registry.inFlight("anthropic:claude-haiku-4-5")).isZero();
        assertThat(registry.latencyMillis("anthropic:claude-haiku-4-5")).isPresent();
    }

    @Test
    void groupStopsOnNonRetryableError() {
        ModelRouter router = groupRouter("priority");
        when(openAiProvider.complete(any()))
                .thenThrow(new ContextWindowExceededException("openai", "gpt-4o-mini", null));

        assertThatThrownBy(() -> router.complete(request("chat-smart")))
                .isInstanceOf(RuntimeException.class);
        verify(anthropicProvider, never()).complete(any());   // non-retryable → no fallback
    }

    @Test
    void budgetAwareRerouteSkipsExhaustedCandidate() {
        // gpt-4o-mini is over its per-model budget → priority's first pick is filtered out → routes to claude.
        ModelBudgetChecker checker = mock(ModelBudgetChecker.class);
        when(checker.anyModelBudgetsConfigured()).thenReturn(true);
        when(checker.isWithinBudget("gpt-4o-mini")).thenReturn(false);
        when(checker.isWithinBudget("claude-haiku-4-5")).thenReturn(true);
        ModelRouter router = groupRouter("priority", checker);

        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(request("claude-haiku-4-5"))).thenReturn(resp);

        assertThat(router.complete(request("chat-smart"))).isSameAs(resp);
        verify(openAiProvider, never()).complete(any());   // the exhausted candidate is never tried
    }

    @Test
    void allCandidatesOverBudgetThrows402() {
        ModelBudgetChecker checker = mock(ModelBudgetChecker.class);
        when(checker.anyModelBudgetsConfigured()).thenReturn(true);
        when(checker.isWithinBudget(any())).thenReturn(false);   // everything exhausted
        ModelRouter router = groupRouter("priority", checker);

        assertThatThrownBy(() -> router.complete(request("chat-smart")))
                .isInstanceOf(BudgetExceededException.class);
        verify(openAiProvider, never()).complete(any());
        verify(anthropicProvider, never()).complete(any());
    }

    @Test
    void aCandidateWhoseBreakerIsOpenIsFilteredOut() {
        ModelRouter router = groupRouter("priority");          // priority → openai would be first…
        breakers.circuitBreaker("openai").transitionToOpenState();   // …but openai is cooling down
        when(anthropicProvider.complete(request("claude-haiku-4-5")))
                .thenReturn(dummyResponse("claude-haiku-4-5"));

        router.complete(request("chat-smart"));

        verify(openAiProvider, never()).complete(any());            // filtered out — never tried
        verify(anthropicProvider).complete(request("claude-haiku-4-5"));
    }

    @Test
    void whenEveryCandidateBreakerIsOpenItDegradesToTheFullSetRatherThanFailWithNone() {
        ModelRouter router = groupRouter("priority");
        breakers.circuitBreaker("openai").transitionToOpenState();
        breakers.circuitBreaker("anthropic").transitionToOpenState();

        // Both cooling down → degrade to the full set and still attempt; the open breakers reject the
        // calls (CallNotPermitted) so the chain exhausts — but it never fails with "no candidates".
        assertThatThrownBy(() -> router.complete(request("chat-smart")))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void imageRequestSkipsTextOnlyCandidateAndRoutesToVision() {
        // priority would pick gpt-4o-mini (index 0), but the catalog marks it text-only — so an image
        // request filters it out and claude-haiku-4-5 (vision) serves instead. The vision bug, fixed.
        ModelRouter router = groupRouter("priority");
        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(any())).thenReturn(resp);

        assertThat(router.complete(imageRequest("chat-smart"))).isSameAs(resp);
        verify(openAiProvider, never()).complete(any());          // the text-only candidate is never tried
        verify(anthropicProvider).complete(any());
    }

    /** A router with two tiers: frontier (gpt-4o-mini) downgrades to balanced (claude-haiku-4-5). */
    private ModelRouter tieredRouter(ModelBudgetChecker checker) {
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        var frontier = new RoutingProperties.ModelGroup("priority",
                List.of(new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1)), "balanced");
        var balanced = new RoutingProperties.ModelGroup("priority",
                List.of(new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)));
        CandidateResolver resolver = new CandidateResolver(new RoutingProperties(List.of(), "openai",
                Map.of("frontier", frontier, "balanced", balanced)), NO_OP_WHEN);
        RouteFilterChain chain = new RouteFilterChain(
                List.of(constraintFilter, new BudgetFilter(checker),
                        new HealthFilter(breakers, NO_OP_COOLDOWN)), "");
        return new ModelRouter(List.of(openAiProvider, anthropicProvider), LEGACY,
                breakers, NO_WAIT_RETRY, PROPS, NO_OP_RESOLVER, resolver, STRATEGY_REGISTRY, registry, chain,
                NO_OP_HEALTH, NO_OP_COOLDOWN, null);
    }

    @Test
    void exhaustedTierDowngradesToTheNextTier() {
        // frontier's only model is over budget → no affordable candidate → downgrade to balanced, which serves.
        ModelBudgetChecker checker = mock(ModelBudgetChecker.class);
        when(checker.anyModelBudgetsConfigured()).thenReturn(true);
        when(checker.isWithinBudget("gpt-4o-mini")).thenReturn(false);
        when(checker.isWithinBudget("claude-haiku-4-5")).thenReturn(true);
        ModelRouter router = tieredRouter(checker);
        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(request("claude-haiku-4-5"))).thenReturn(resp);

        assertThat(router.complete(request("frontier"))).isSameAs(resp);
        verify(openAiProvider, never()).complete(any());          // frontier tier was unavailable
        verify(anthropicProvider).complete(request("claude-haiku-4-5"));
    }

    @Test
    void capabilityGapEscalatesUpToAMoreCapableTier() {
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        // economy's only model (gpt-4o-mini) is text-only in the catalog; balanced (claude-haiku-4-5) is
        // vision-capable and sits ABOVE economy (balanced downgrades to economy). An image request that
        // enters at economy must ESCALATE UP to balanced — not downgrade to a cheaper, less-capable tier.
        var economy = new RoutingProperties.ModelGroup("priority",
                List.of(new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1)), null);
        var balanced = new RoutingProperties.ModelGroup("priority",
                List.of(new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)), "economy");
        CandidateResolver resolver = new CandidateResolver(new RoutingProperties(List.of(), "openai",
                Map.of("economy", economy, "balanced", balanced)), NO_OP_WHEN);
        RouteFilterChain chain = new RouteFilterChain(
                List.of(constraintFilter, new BudgetFilter(NO_BUDGETS),
                        new HealthFilter(breakers, NO_OP_COOLDOWN)), "");
        ModelRouter router = new ModelRouter(List.of(openAiProvider, anthropicProvider), LEGACY,
                breakers, NO_WAIT_RETRY, PROPS, NO_OP_RESOLVER, resolver, STRATEGY_REGISTRY, registry, chain,
                NO_OP_HEALTH, NO_OP_COOLDOWN, null);

        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(any())).thenReturn(resp);

        assertThat(router.complete(imageRequest("economy"))).isSameAs(resp);
        verify(openAiProvider, never()).complete(any());          // text-only tier escalated past
        verify(anthropicProvider).complete(any());
    }

    @Test
    void allTiersExhaustedPropagatesTheLastTiersReason() {
        // every tier over budget → 402 propagates only after the whole chain is exhausted.
        ModelBudgetChecker checker = mock(ModelBudgetChecker.class);
        when(checker.anyModelBudgetsConfigured()).thenReturn(true);
        when(checker.isWithinBudget(any())).thenReturn(false);
        ModelRouter router = tieredRouter(checker);

        assertThatThrownBy(() -> router.complete(request("frontier")))
                .isInstanceOf(BudgetExceededException.class);
        verify(openAiProvider, never()).complete(any());
        verify(anthropicProvider, never()).complete(any());
    }

    @Test
    void concreteModelWithImageFlowsThroughConstraintFilterToVision() {
        // The unification payoff: a CONCRETE model (not a group) now runs the same filter chain. The
        // catalog marks gpt-4o-mini text-only, so an image request filters it out and the request falls
        // through to a vision-capable candidate (claude-haiku-4-5, the anthropic fallback). Previously a
        // concrete model took the legacy path and would have silently dropped the image.
        ModelRouter router = groupRouter("priority");
        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(any())).thenReturn(resp);

        assertThat(router.complete(imageRequest("gpt-4o-mini"))).isSameAs(resp);
        verify(openAiProvider, never()).complete(any());   // text-only candidate filtered out
        verify(anthropicProvider).complete(any());
    }

    @Test
    void familyPreferenceOverridesTheTierStrategy() {
        // chat-smart's strategy would pick gpt-4o-mini (index 0), but the resolver's inferred family
        // preference (anthropic) routes the request to the anthropic candidate instead — in-family.
        ModelRouter router = groupRouter("priority");
        MDC.put(ModelRouter.PREFERRED_PROVIDER, "anthropic");
        try {
            var resp = dummyResponse("claude-haiku-4-5");
            when(anthropicProvider.complete(request("claude-haiku-4-5"))).thenReturn(resp);

            assertThat(router.complete(request("chat-smart"))).isSameAs(resp);
            verify(anthropicProvider).complete(request("claude-haiku-4-5"));
            verify(openAiProvider, never()).complete(any());
        } finally {
            MDC.remove(ModelRouter.PREFERRED_PROVIDER);
        }
    }

    @Test
    void familyPreferenceForAnAbsentProviderFallsBackToTheStrategy() {
        // preferred provider isn't a candidate in this tier → the strategy decides normally (no override).
        ModelRouter router = groupRouter("priority");
        MDC.put(ModelRouter.PREFERRED_PROVIDER, "ollama");   // not in chat-smart
        try {
            var resp = dummyResponse("gpt-4o-mini");
            when(openAiProvider.complete(request("gpt-4o-mini"))).thenReturn(resp);

            assertThat(router.complete(request("chat-smart"))).isSameAs(resp);   // priority → openai
            verify(openAiProvider).complete(request("gpt-4o-mini"));
        } finally {
            MDC.remove(ModelRouter.PREFERRED_PROVIDER);
        }
    }

    @Test
    void ungroupedModelRoutesViaConcreteCandidates() {
        ModelRouter router = groupRouter("priority");          // only "chat-smart" is a group
        var resp = dummyResponse("gpt-4o-mini");
        when(openAiProvider.complete(request("gpt-4o-mini"))).thenReturn(resp);
        // "gpt-4o-mini" is not a group → legacy path → LEGACY strategy returns "openai"
        assertThat(router.complete(request("gpt-4o-mini"))).isSameAs(resp);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    private static ChatCompletionRequest request(String model) {
        return new ChatCompletionRequest(model, List.of(new ChatMessage("user", "Hello")), null, null, false);
    }

    private static ChatCompletionRequest imageRequest(String model) {
        ChatMessage m = new ChatMessage("user", "describe",
                List.of(ContentPart.text("describe"), ContentPart.image("http://img")));
        return new ChatCompletionRequest(model, List.of(m), null, null, false);
    }

    private static ChatCompletionResponse dummyResponse(String model) {
        return new ChatCompletionResponse("id-test", "chat.completion", 1700000000L, model,
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Hi"), "stop")),
                new Usage(10, 5, 15));
    }
}
