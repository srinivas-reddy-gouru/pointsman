package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.ModelAliasProperties;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.ContextWindowExceededException;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RandomStrategy;
import dev.pointsman.gateway.routing.strategy.RoundRobinStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.ratelimit.BudgetGate;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Optional;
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
    private final ConstraintFilter constraintFilter = new ConstraintFilter(TestRegistries.catalog(
            new RoutingProperties(List.of(), "openai", Map.of()),
            new PricingProperties(Map.of()), new ModelAliasProperties(Map.of()),
            new CatalogProperties(Map.of(
                    "gpt-4o-mini", new CatalogProperties.ModelMetadata(
                            "openai", "gpt-4o", "economy", null, List.of("text"), 128000, List.of(), List.of()),
                    "claude-haiku-4-5", new CatalogProperties.ModelMetadata(
                            "anthropic", "claude-haiku", "economy", null, List.of("text", "image"), 200000, List.of(), List.of())))));

    private static final ProviderProperties PROPS = new ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2");
    private static final RetryRegistry NO_WAIT_RETRY = RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build());
    private static final RoutingStrategyRegistry STRATEGY_REGISTRY = new RoutingStrategyRegistry(
            List.of(new PriorityStrategy(), new WeightedRandomStrategy(),
                    new RoundRobinStrategy(), new RandomStrategy()),
            "priority");
    private static final dev.pointsman.gateway.routing.WhenExpressionEvaluator NO_OP_WHEN =
            new dev.pointsman.gateway.routing.WhenExpressionEvaluator();
    private static final dev.pointsman.gateway.routing.ProviderHealthRegistry NO_OP_HEALTH =
            new dev.pointsman.gateway.routing.ProviderHealthRegistry(
                    new RoutingProperties(List.of(), "openai"));

    /** FRESH per router (slice ②): the ladder writes cooldowns (429 + 5xx, REQ-S9-04) and
     *  strictly honors them per rung — a shared static would poison later tests. */
    private static dev.pointsman.gateway.routing.CooldownCache freshCooldown() {
        return new dev.pointsman.gateway.routing.CooldownCache(java.util.Optional.empty(), 5);
    }

    /** Builds a router whose {@code chat-smart} group has the given strategy + two candidates. */
    private ModelRouter groupRouter(String strategy) {
        return groupRouter(strategy, STRATEGY_REGISTRY);
    }

    private ModelRouter groupRouter(String strategy, RoutingStrategyRegistry strategies) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup(strategy, List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)));
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai", Map.of("chat-smart", group)), NO_OP_WHEN);
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        dev.pointsman.gateway.routing.CooldownCache cooldown = freshCooldown();
        RouteFilterChain chain = new RouteFilterChain(
                List.of(constraintFilter, new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown))), "");
        ModelRouter permissiveRouter = new ModelRouter(List.of(openAiProvider, anthropicProvider),
                breakers, NO_WAIT_RETRY,
                resolver, strategies, registry, chain, NO_OP_HEALTH, cooldown,
                null, null, null, TestLadders.ladder(resolver, cooldown));
        permissiveRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
        return permissiveRouter;
    }

    @Test
    void jevStrategyReceivesFilteredCandidatesAndRequestOwnedMemo() {
        var seen = new java.util.ArrayList<dev.pointsman.gateway.routing.strategy.RoutingContext>();
        var jev = new dev.pointsman.gateway.routing.strategy.RoutingStrategy() {
            public String name() { return "jev"; }
            public dev.pointsman.gateway.routing.strategy.RoutingDecision select(
                    dev.pointsman.gateway.routing.strategy.RoutingContext context, List<RouteCandidate> candidates) {
                seen.add(context);
                assertThat(candidates).extracting(RouteCandidate::providerName).containsExactly("openai");
                return dev.pointsman.gateway.routing.strategy.RoutingDecision.of(candidates.getFirst(), "jev");
            }
        };
        breakers.circuitBreaker("anthropic").transitionToOpenState();
        for (String configured : java.util.Arrays.asList("jev", null)) {
            ModelRouter router = groupRouter(configured, new RoutingStrategyRegistry(List.of(new PriorityStrategy(), jev), "jev"));
            when(openAiProvider.complete(request("gpt-4o-mini"))).thenReturn(dummyResponse("gpt-4o-mini"));
            var capture = new RoutingOutcome.Capture();
            router.complete(request("chat-smart"), Map.of(), capture);
            assertThat(seen.getLast().jevMemo()).isSameAs(capture.jevMemo());
            assertThat(seen.getLast().groupName()).isEqualTo("chat-smart");
        }
        assertThat(seen).hasSize(2);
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

    /** A gate that reports a model-keyed refusal for exactly one model, budget always allowed. */
    private static dev.pointsman.gateway.ratelimit.BudgetGate modelLimitedGate(String limitedModel) {
        return new dev.pointsman.gateway.ratelimit.BudgetGate() {
            @Override
            public java.util.List<dev.pointsman.gateway.routing.strategy.RouteCandidate> filterAffordable(
                    java.util.List<dev.pointsman.gateway.routing.strategy.RouteCandidate> candidates,
                    boolean isTarget) {
                return candidates;
            }

            @Override
            public Attempt reserve(String model) {
                if (!limitedModel.equals(model)) {
                    return ALLOWED;
                }
                return new Attempt() {
                    @Override public boolean allowed() { return false; }
                    @Override public ModelLimit modelLimit() {
                        return new ModelLimit("rpm:scope", 7000);
                    }
                    @Override public void reconcile(long p, long c) { }
                    @Override public void markServingDeferred() { }
                    @Override public void release() { }
                };
            }

            @Override public void reconcileServing(long p, long c) { }
            @Override public java.util.Optional<java.math.BigDecimal> remaining() {
                return java.util.Optional.empty();
            }
            @Override public java.math.BigDecimal cheapestEstCost(java.util.List<String> models) {
                return java.math.BigDecimal.ZERO;
            }
        };
    }

    @Test
    void aModelRuleLimitedArmIsEliminatedAndTheSiblingServesUnpenalized() {
        // The fix's router half: priority would pick gpt-4o-mini, but its model-keyed rule
        // crossed - the arm is ELIMINATED (the BudgetReserved shape), the sibling serves, and
        // the eliminated arm is never recorded as a failed attempt (capacity is not quality).
        ModelRouter router = groupRouter("priority");
        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(any())).thenReturn(resp);
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();

        ChatCompletionResponse served = router.complete(request("chat-smart"), Map.of(),
                capture, null, null, modelLimitedGate("gpt-4o-mini"));

        assertThat(served).isSameAs(resp);
        verify(openAiProvider, never()).complete(any());   // eliminated pre-dispatch, never called
        assertThat(capture.failedAttempts())
                .as("a model-keyed crossing must not become a bandit penalty - the reward "
                        + "finding's capacity-vs-quality line, upheld here")
                .isEmpty();
    }

    @Test
    void aModelRuleLimitedSoleArmRefusesWithTheRateLimitGrammarNotA503() {
        // Both candidates limited: the resource exists, the operator's own cap said no - the
        // terminal is the admission-refusal grammar (429) carrying the derived hint, never a 503.
        ModelRouter router = groupRouter("priority");
        var gate = new dev.pointsman.gateway.ratelimit.BudgetGate() {
            @Override
            public java.util.List<dev.pointsman.gateway.routing.strategy.RouteCandidate> filterAffordable(
                    java.util.List<dev.pointsman.gateway.routing.strategy.RouteCandidate> candidates,
                    boolean isTarget) {
                return candidates;
            }
            @Override public Attempt reserve(String model) {
                return new Attempt() {
                    @Override public boolean allowed() { return false; }
                    @Override public ModelLimit modelLimit() {
                        return new ModelLimit("rpm:scope", 7000);
                    }
                    @Override public void reconcile(long p, long c) { }
                    @Override public void markServingDeferred() { }
                    @Override public void release() { }
                };
            }
            @Override public void reconcileServing(long p, long c) { }
            @Override public java.util.Optional<java.math.BigDecimal> remaining() {
                return java.util.Optional.empty();
            }
            @Override public java.math.BigDecimal cheapestEstCost(java.util.List<String> models) {
                return java.math.BigDecimal.ZERO;
            }
        };

        assertThatThrownBy(() -> router.complete(request("chat-smart"), Map.of(),
                new RoutingOutcome.Capture(), null, null, gate))
                .isInstanceOf(dev.pointsman.gateway.ratelimit.RateLimitDeniedException.class)
                .satisfies(t -> {
                    var denied = (dev.pointsman.gateway.ratelimit.RateLimitDeniedException) t;
                    assertThat(denied.dimension()).isEqualTo("rpm");
                    assertThat(denied.retryAfterSeconds())
                            .as("the derived time-to-room survives to the terminal hint")
                            .isEqualTo(7L);
                });
        verify(openAiProvider, never()).complete(any());
        verify(anthropicProvider, never()).complete(any());
    }

    @Test
    void consistencyModeRefusesTypedWhenACorrectnessFilterRemovesThePinnedModel() {
        // The pre-attempt half of REQ-S9-03. The image request drops text-only gpt-4o-mini via the
        // constraint filter; availability serves claude instead (the test above - the full-set-
        // stands fallback). Under consistency that substitution is exactly what the header
        // forbids, and attempting an incapable model would break the filter - so the refusal is
        // TYPED and PRE-ATTEMPT: nothing is tried, nothing is substituted.
        ModelRouter router = groupRouter("priority");
        PipelineContext pinned = new PipelineContext(null, null, null,
                new ResolutionOutcome.Target("gpt-4o-mini", ResolutionOutcome.Reason.EXACT,
                        new ResolutionOutcome.Disclosure("gpt-4o-mini", "gpt-4o-mini",
                                List.of(ResolutionOutcome.Reason.EXACT))));
        var consistency = new dev.pointsman.gateway.api.RouteDirectives(
                dev.pointsman.gateway.api.RouteDirectives.Mode.CONSISTENCY,
                dev.pointsman.gateway.api.RouteDirectives.Preference.BALANCED, null);

        assertThatThrownBy(() -> router.complete(imageRequest("chat-smart"), Map.of(),
                new RoutingOutcome.Capture(), pinned, consistency))
                .isInstanceOf(dev.pointsman.gateway.exception.AllModelsUnavailableException.class)
                .hasMessageContaining("gpt-4o-mini")
                .hasMessageContaining("consistency");
        verify(openAiProvider, never()).complete(any());
        verify(anthropicProvider, never()).complete(any());   // substitution forbidden - never tried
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
        dev.pointsman.gateway.routing.CooldownCache cooldown = freshCooldown();
        RouteFilterChain chain = new RouteFilterChain(
                List.of(constraintFilter, new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown))), "");
        ModelRouter router = new ModelRouter(List.of(openAiProvider, anthropicProvider),
                breakers, NO_WAIT_RETRY, resolver, STRATEGY_REGISTRY, registry, chain,
                NO_OP_HEALTH, cooldown, null, null, null,
                TestLadders.ladder(resolver, cooldown));
        router.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)

        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(any())).thenReturn(resp);

        assertThat(router.complete(imageRequest("economy"))).isSameAs(resp);
        verify(openAiProvider, never()).complete(any());          // text-only tier escalated past
        verify(anthropicProvider).complete(any());
    }

    @Test
    void concreteModelWithImageFlowsThroughConstraintFilterToVision() {
        // The unification payoff: a CONCRETE model (not a group) runs the SAME filter chain. The
        // catalog marks gpt-4o-mini text-only, so an image request filters it out and the request
        // falls through to a vision-capable candidate (claude-haiku-4-5, the anthropic fallback in
        // the snapshot tail). This is the hardened path — concreteRoute names gpt-4o-mini's
        // provider from the pinned snapshot, then ConstraintFilter (reading the image request)
        // drops the text-only candidate.
        ModelRouter router = groupRouter("priority");
        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(any())).thenReturn(resp);

        assertThat(router.complete(imageRequest("gpt-4o-mini"), Map.of(),
                new RoutingOutcome.Capture(), pipeline("gpt-4o-mini"))).isSameAs(resp);
        verify(openAiProvider, never()).complete(any());   // text-only candidate filtered out
        verify(anthropicProvider).complete(any());
    }

    /** A production-shaped context over a PROPS-seeded snapshot (names gpt-4o-mini→openai, the
     *  fallback tail claude-haiku-4-5→anthropic); requires(r) is none() — ConstraintFilter reads
     *  the raw request, not the pipeline, for the modality gate. */
    private static PipelineContext pipeline(String model) {
        var snapshot = TestRegistries.ofProviders(PROPS).snapshot();
        var allowSet = new dev.pointsman.gateway.identity.EffectiveAllowSetCalculator(true).compute(
                dev.pointsman.gateway.identity.TestBundles.bundle(null, true, null, null, null, dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE, dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE, dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE, dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE, null),
                snapshot);
        return new PipelineContext(snapshot, allowSet, Requirements.none(),
                new ResolutionOutcome.Target(model, ResolutionOutcome.Reason.EXACT,
                        new ResolutionOutcome.Disclosure(model, model,
                                List.of(ResolutionOutcome.Reason.EXACT))));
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
    void ungroupedModelWithoutPipelineFailsLoudly() {
        ModelRouter router = groupRouter("priority");          // only "chat-smart" is a group
        // "gpt-4o-mini" is not a group → concrete-model routing REQUIRES the Gate-1 pipeline
        // context (the legacy no-pipeline fall-through was removed); reaching it without one is
        // a broken caller contract and fails loudly. Snapshot-routed concrete-model behavior is
        // covered in ModelRouterTest with a real PipelineContext.
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> router.complete(request("gpt-4o-mini")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("without a pipeline context");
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

    /**
     * B-2 (cost leaks on every fallback) — the OLD code reconciled ONCE against the final response, so a
     * request that failed over A→B never charged A's attempt. Slice ③ moved budget PER-ATTEMPT: each
     * attempt reserves and reconciles its OWN cost. Here A (openai) fails and B (anthropic) serves; the
     * recording gate proves A reconciled (0,0) (failed → refund + the unbilled-attempt drift) and B
     * reconciled its real 10/5 tokens — the serving attempt is charged correctly through the failover.
     *
     * <p>Flip-to-red (money-code evidence standard): neuter the serving reconcile in ModelRouter
     * ({@code budgetAttempt.reconcile(promptTokensOf(response), …)}) and B reconciles (0,0) → this reddens.
     */
    @Test
    void fallbackServeReconcilesEachAttemptsOwnCost_B2() {
        ModelRouter router = groupRouter("priority");
        when(openAiProvider.complete(request("gpt-4o-mini")))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));   // A fails (retryable)
        when(anthropicProvider.complete(request("claude-haiku-4-5")))
                .thenReturn(dummyResponse("claude-haiku-4-5"));                       // B serves (Usage 10/5/15)

        RecordingBudgetGate gate = new RecordingBudgetGate();
        router.complete(request("chat-smart"), Map.of(), new RoutingOutcome.Capture(), null,
                dev.pointsman.gateway.api.RouteDirectives.DEFAULTS, gate);

        assertThat(gate.reserved).containsExactly("gpt-4o-mini", "claude-haiku-4-5");   // both attempts reserved
        assertThat(gate.reconciled)
                .containsEntry("gpt-4o-mini", List.of(0L, 0L))        // A failed → reconcile(0,0)
                .containsEntry("claude-haiku-4-5", List.of(10L, 5L)); // B served → its own actual tokens
    }

    /**
     * B-1 (the reserve, not the filter, is the gate) — the affordability filter is best-effort, so two
     * requests can both filter in the same cheap model but only one wins the atomic reserve. The loser must
     * NOT 402: a lost reserve is a {@code BudgetReserved} rung → drop to the next affordable model and
     * reserve again. Here the cheap primary's reserve is DENIED (lost race) and the request still serves via
     * the next candidate — a rung, not a terminal 402.
     */
    @Test
    void lostReserveRaceDropsToTheNextAffordableModel_B1() {
        ModelRouter router = groupRouter("priority");
        when(anthropicProvider.complete(request("claude-haiku-4-5")))
                .thenReturn(dummyResponse("claude-haiku-4-5"));   // the next candidate serves

        RecordingBudgetGate gate = new RecordingBudgetGate("gpt-4o-mini");   // primary loses the reserve race
        ChatCompletionResponse resp = router.complete(request("chat-smart"), Map.of(),
                new RoutingOutcome.Capture(), null, dev.pointsman.gateway.api.RouteDirectives.DEFAULTS, gate);

        assertThat(resp.model()).isEqualTo("claude-haiku-4-5");             // served, not 402
        assertThat(gate.reserved).containsExactly("gpt-4o-mini", "claude-haiku-4-5");  // A reserved+lost, B reserved+won
        verify(openAiProvider, never()).complete(any());                   // the denied primary never dispatched
    }

    /** Records every reserve + per-attempt reconcile; {@code deniedModel} simulates a lost reserve race. */
    private static final class RecordingBudgetGate implements BudgetGate {
        final List<String> reserved = new java.util.ArrayList<>();
        final Map<String, List<Long>> reconciled = new LinkedHashMap<>();
        private final String deniedModel;   // null = every reserve succeeds

        RecordingBudgetGate() { this(null); }
        RecordingBudgetGate(String deniedModel) { this.deniedModel = deniedModel; }

        @Override public List<RouteCandidate> filterAffordable(List<RouteCandidate> c, boolean isTarget) {
            return c;
        }
        @Override public Attempt reserve(String model) {
            reserved.add(model);
            boolean allowed = !model.equals(deniedModel);
            return new Attempt() {
                @Override public boolean allowed() { return allowed; }
                @Override public void reconcile(long p, long c) { reconciled.put(model, List.of(p, c)); }
                @Override public void markServingDeferred() { }
                @Override public void release() { reconciled.put(model, List.of(-1L, -1L)); }
            };
        }
        @Override public void reconcileServing(long p, long c) { }
        @Override public Optional<BigDecimal> remaining() { return Optional.empty(); }
        @Override public BigDecimal cheapestEstCost(List<String> m) { return BigDecimal.ZERO; }
    }

    // ── fast-refusal v6: on a GROUP route the candidate filter reads the cooldown before the first reserve ──────────

    /** The group router above, with the caller's cooldown cache in the health filter, the credential pool and the ladder. */
    private ModelRouter groupRouterReading(dev.pointsman.gateway.routing.CooldownCache cooldown) {
        RoutingProperties.ModelGroup group = new RoutingProperties.ModelGroup("priority", List.of(
                new RoutingProperties.Candidate("openai", "gpt-4o-mini", 1),
                new RoutingProperties.Candidate("anthropic", "claude-haiku-4-5", 1)));
        CandidateResolver resolver = new CandidateResolver(
                new RoutingProperties(List.of(), "openai", Map.of("chat-smart", group)), NO_OP_WHEN);
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        RouteFilterChain chain = new RouteFilterChain(
                List.of(constraintFilter, new HealthFilter(breakers, cooldown, ProviderCredentialPool.deploymentOnly(cooldown))), "");
        ModelRouter permissiveRouter = new ModelRouter(List.of(openAiProvider, anthropicProvider), breakers, NO_WAIT_RETRY,
                resolver, STRATEGY_REGISTRY, registry, chain, NO_OP_HEALTH, cooldown, null, null, null,
                TestLadders.ladder(resolver, cooldown));
        permissiveRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
        return permissiveRouter;
    }

    /** UNRECORDED, as the real gate decides it: refuses every model. reserve() throws too, as the real gate's does. */
    private static final class DecidedGroupGate implements BudgetGate {
        final java.util.concurrent.atomic.AtomicInteger reserves = new java.util.concurrent.atomic.AtomicInteger();
        @Override public void refuseIfDecided() {
            throw new dev.pointsman.gateway.exception.AdmissionUnrecordedException("decided (test)");
        }
        @Override public List<RouteCandidate> filterAffordable(List<RouteCandidate> c, boolean t) { return c; }
        @Override public Attempt reserve(String model) {
            reserves.incrementAndGet();
            throw new dev.pointsman.gateway.exception.AdmissionUnrecordedException("decided (test)");
        }
        @Override public void reconcileServing(long p, long c) { }
        @Override public Optional<BigDecimal> remaining() { return Optional.empty(); }
        @Override public BigDecimal cheapestEstCost(List<String> models) { return BigDecimal.ZERO; }
    }

    @Test
    void aDecidedRefusalOnAGroupRouteReadsNoCooldownAndReservesNothing() {
        var cooldown = org.mockito.Mockito.spy(freshCooldown());
        var gate = new DecidedGroupGate();
        assertThatThrownBy(() -> groupRouterReading(cooldown).complete(request("chat-smart"), Map.of(),
                new RoutingOutcome.Capture(), null, null, gate))
                .isInstanceOf(dev.pointsman.gateway.exception.AdmissionUnrecordedException.class);
        org.mockito.Mockito.verify(cooldown, never()).isOnCooldown(any());
        verify(openAiProvider, never()).complete(any());
        verify(anthropicProvider, never()).complete(any());
        assertThat(gate.reserves.get()).isZero();
    }

    @Test
    void aDecidedStreamRefusalOnAGroupRouteReadsNoCooldownAndReservesNothing() {
        var cooldown = org.mockito.Mockito.spy(freshCooldown());
        var gate = new DecidedGroupGate();
        var flux = groupRouterReading(cooldown).stream(new ChatCompletionRequest("chat-smart",
                List.of(new ChatMessage("user", "Hello")), 64, null, true), Map.of(), new RoutingOutcome.Capture(), null, null, gate);
        reactor.test.StepVerifier.create(flux)
                .expectError(dev.pointsman.gateway.exception.AdmissionUnrecordedException.class)
                .verify(java.time.Duration.ofSeconds(5));
        org.mockito.Mockito.verify(cooldown, never()).isOnCooldown(any());
        verify(openAiProvider, never()).stream(any());
        assertThat(gate.reserves.get()).isZero();
    }

    /** Control (passes before and after v6): on this route an undecided gate's first reserve comes AFTER the candidate
     *  filter has read the cooldown - the read stage 159 traced - so the never() above is not vacuous. */
    @Test
    void anUndecidedGateOnAGroupRouteReadsTheCooldownBeforeItsFirstReserve() {
        var cooldown = org.mockito.Mockito.spy(freshCooldown());
        var readsAtFirstReserve = new java.util.concurrent.atomic.AtomicLong(-1);
        BudgetGate counting = new BudgetGate() {
            @Override public List<RouteCandidate> filterAffordable(List<RouteCandidate> c, boolean t) { return c; }
            @Override public Attempt reserve(String model) {
                readsAtFirstReserve.compareAndSet(-1, org.mockito.Mockito.mockingDetails(cooldown).getInvocations().stream()
                        .filter(i -> i.getMethod().getName().equals("isOnCooldown")).count());
                return ALLOWED;
            }
            @Override public void reconcileServing(long p, long c) { }
            @Override public Optional<BigDecimal> remaining() { return Optional.empty(); }
            @Override public BigDecimal cheapestEstCost(List<String> models) { return BigDecimal.ZERO; }
        };
        when(openAiProvider.complete(any())).thenReturn(dummyResponse("gpt-4o-mini"));
        groupRouterReading(cooldown).complete(request("chat-smart"), Map.of(), new RoutingOutcome.Capture(), null, null, counting);
        assertThat(readsAtFirstReserve.get()).as("cooldown reads before the first reserve").isPositive();
    }
}
