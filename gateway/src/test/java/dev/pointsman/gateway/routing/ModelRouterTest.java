package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.config.ProviderProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.exception.ContextWindowExceededException;
import dev.pointsman.gateway.exception.ModelNotFoundException;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RandomStrategy;
import dev.pointsman.gateway.routing.strategy.RoundRobinStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
import dev.pointsman.gateway.tenancy.PricingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for concrete-model routing and the fallback chain in {@link ModelRouter} — on the
 * ONE (hardened) path: every concrete-model request carries a {@link PipelineContext} whose
 * pinned snapshot NAMES the model's provider, exactly as the HTTP pipeline supplies it after
 * Gate-1 resolution. The legacy provider-by-prefix path (StaticRulesRouter + supports()
 * substitution) is deleted; the two invariant tests at the bottom pin that reaching the router
 * without a pipeline (or with a model the snapshot doesn't know) FAILS LOUDLY instead of
 * silently substituting a wrong provider's model.
 *
 * <p>All three providers are mocked; the registry is a real yaml-seeded {@link ModelRegistry}
 * (the cold-boot production path), so model→provider comes from the snapshot like production.
 *
 * <p>LENIENT strictness: the shared seed/fixture stubs aren't all used by every test.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ModelRouterTest {

    @Mock LlmProvider openAiProvider;
    @Mock LlmProvider anthropicProvider;
    @Mock LlmProvider ollamaProvider;

    ModelRouter router;

    /** Empty filter chain — mechanics tests exercise routing, not the filter stack. */
    private static final RouteFilterChain EMPTY_CHAIN = new RouteFilterChain(List.of(), "");

    private static final ProviderProperties PROPS = new ProviderProperties(
            "gpt-4o-mini", "claude-haiku-4-5", "llama3.2");

    /**
     * The pinned registry: the three provider fallback models (seeded from PROPS, provider
     * inferred by the seed) plus {@code o1-preview} (pricing-seeded → default provider openai).
     * This snapshot is what names each model's provider — the job the (now deleted)
     * StaticRulesRouter prefix rules used to do.
     */
    private static final ModelRegistry REGISTRY = TestRegistries.seeded(
            null,
            new PricingProperties(Map.of(
                    "o1-preview", new PricingProperties.ModelRate(
                            new BigDecimal("0.01"), new BigDecimal("0.03")))),
            null, null, PROPS);

    /** No-wait retry: each provider is tried once before failing over. */
    private static final RetryRegistry NO_WAIT_RETRY =
            RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build());

    private static final dev.pointsman.gateway.routing.WhenExpressionEvaluator NO_OP_WHEN =
            new dev.pointsman.gateway.routing.WhenExpressionEvaluator();

    /** No configured model groups → every test here exercises concrete-model routing. */
    private static final CandidateResolver NO_GROUPS =
            new CandidateResolver(new RoutingProperties(List.of(), "openai", Map.of()), NO_OP_WHEN);

    private static final RoutingStrategyRegistry STRATEGY_REGISTRY = new RoutingStrategyRegistry(
            List.of(new PriorityStrategy(), new WeightedRandomStrategy(),
                    new RoundRobinStrategy(), new RandomStrategy()),
            "priority");

    private static final dev.pointsman.gateway.routing.ProviderHealthRegistry NO_OP_HEALTH =
            new dev.pointsman.gateway.routing.ProviderHealthRegistry(
                    new RoutingProperties(List.of(), "openai"));

    /** FRESH per router (slice ②): the ladder writes cooldowns (429 + 5xx, REQ-S9-04) and
     *  strictly honors them per rung — a shared static would poison later tests. */
    private static dev.pointsman.gateway.routing.CooldownCache freshCooldown() {
        return new dev.pointsman.gateway.routing.CooldownCache(java.util.Optional.empty(), 5);
    }

    private ModelRouter newRouter() {
        return routerWith(CircuitBreakerRegistry.ofDefaults(), NO_WAIT_RETRY);
    }

    /** V52: the same router with injectable breaker and retry registries (a retried send; an open breaker). */
    private ModelRouter routerWith(CircuitBreakerRegistry breakers, RetryRegistry retries) {
        dev.pointsman.gateway.routing.CooldownCache cooldown = freshCooldown();
        ModelRouter permissiveRouter = new ModelRouter(
                List.of(openAiProvider, anthropicProvider, ollamaProvider),
                breakers,
                retries,
                NO_GROUPS,
                STRATEGY_REGISTRY,
                new DeploymentRegistry(),
                EMPTY_CHAIN,
                NO_OP_HEALTH,
                cooldown,
                null, null, null,     // no semantic group router / decision log / advisor in unit tests
                TestLadders.ladder(NO_GROUPS, cooldown));
        permissiveRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
        return permissiveRouter;
    }

    @BeforeEach
    void setUp() {
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        when(ollamaProvider.name()).thenReturn("ollama");
        router = newRouter();
    }

    // ── The pipeline fixture (what the controller supplies after Gate-1) ────────

    /** The anon all-INHERIT chain: A\* = the full serviceable catalog (REQ-S3-12). */
    private static IdentityBundle anonBundle() {
        return dev.pointsman.gateway.identity.TestBundles.bundle(null, true, null, null, null, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, null);
    }

    /** A production-shaped context: pinned snapshot + computed A\* + a Gate-1 Target outcome. */
    private static PipelineContext pipeline(String model) {
        RegistrySnapshot snapshot = REGISTRY.snapshot();
        EffectiveAllowSet allowSet =
                new EffectiveAllowSetCalculator(true).compute(anonBundle(), snapshot);
        return new PipelineContext(snapshot, allowSet, Requirements.none(),
                new ResolutionOutcome.Target(model, ResolutionOutcome.Reason.EXACT,
                        new ResolutionOutcome.Disclosure(model, model,
                                List.of(ResolutionOutcome.Reason.EXACT))));
    }

    private ChatCompletionResponse complete(String model) {
        return router.complete(request(model), Map.of(), new RoutingOutcome.Capture(),
                pipeline(model));
    }

    // ── Provider selection via the pinned snapshot ──────────────────────────────

    @Test
    void routesGptToOpenAi() {
        var req  = request("gpt-4o-mini");
        var resp = dummyResponse("gpt-4o-mini");
        when(openAiProvider.complete(req)).thenReturn(resp);

        assertThat(complete("gpt-4o-mini")).isSameAs(resp);
        verify(anthropicProvider, never()).complete(any());
        verify(ollamaProvider,    never()).complete(any());
    }

    @Test
    void routesO1ToOpenAi() {
        var req  = request("o1-preview");
        var resp = dummyResponse("o1-preview");
        when(openAiProvider.complete(req)).thenReturn(resp);

        assertThat(complete("o1-preview")).isSameAs(resp);
        verify(anthropicProvider, never()).complete(any());
    }

    @Test
    void routesClaudeToAnthropic() {
        var req  = request("claude-haiku-4-5");
        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(req)).thenReturn(resp);

        assertThat(complete("claude-haiku-4-5")).isSameAs(resp);
        verify(openAiProvider,  never()).complete(any());
        verify(ollamaProvider,  never()).complete(any());
    }

    @Test
    void routesLlamaToOllama() {
        var req  = request("llama3.2");
        var resp = dummyResponse("llama3.2");
        when(ollamaProvider.complete(req)).thenReturn(resp);

        assertThat(complete("llama3.2")).isSameAs(resp);
        verify(openAiProvider,    never()).complete(any());
        verify(anthropicProvider, never()).complete(any());
    }

    // ── Fallback chain (the availability tail from snapshot.providerFallbacks) ──

    @Test
    void fallsBackToAnthropicWhenOpenAiFails() {
        var req         = request("gpt-4o-mini");
        var fallbackReq = request(PROPS.anthropicFallbackModel());  // "claude-haiku-4-5"
        var resp        = dummyResponse(PROPS.anthropicFallbackModel());

        // 13 Nov 2026 (ambiguous-send rule): the failure is now the typed 429 this test always described. It was a raw
        // RuntimeException, an unmapped escape that the dispatch record (rightly) calls UNKNOWN - and an UNKNOWN send is
        // no longer resent. What this test pins, failover after a provider's error answer, is unchanged.
        when(openAiProvider.complete(req)).thenThrow(new dev.pointsman.gateway.exception.RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(fallbackReq)).thenReturn(resp);

        assertThat(complete("gpt-4o-mini")).isSameAs(resp);
        verify(anthropicProvider).complete(fallbackReq);
    }

    @Test
    void throwsWhenAllProvidersFail() {
        // 13 Nov 2026 (ambiguous-send rule): every provider ANSWERS 503 (typed). These were raw RuntimeExceptions, unmapped
        // escapes recorded UNKNOWN, which now end the walk at the first rung with 502 upstream_outcome_unknown
        // (AmbiguousSendRuleTest). Exhaustion after error answers, which this test pins, is unchanged.
        when(openAiProvider.complete(any())).thenThrow(new dev.pointsman.gateway.exception.ProviderUnavailableException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(any())).thenThrow(new dev.pointsman.gateway.exception.ProviderUnavailableException("anthropic", "m", null));
        when(ollamaProvider.complete(any())).thenThrow(new dev.pointsman.gateway.exception.ProviderUnavailableException("ollama", "m", null));

        // Slice ② (REQ-S9-02): exhaustion is the STRUCTURED 503 — machine-readable type +
        // the attempted path — replacing the old generic RuntimeException (CHANGELOG'd).
        assertThatThrownBy(() -> complete("gpt-4o-mini"))
                .isInstanceOf(dev.pointsman.gateway.exception.AllModelsUnavailableException.class)
                .hasMessageContaining("currently unavailable")
                .satisfies(ex -> org.assertj.core.api.Assertions.assertThat(
                        ((dev.pointsman.gateway.exception.AllModelsUnavailableException) ex).attemptedModels())
                        .contains("gpt-4o-mini"));
    }

    /**
     * A-6: when every provider fails with a RETRYABLE error, the chain must be fully exhausted —
     * each provider in [openai → anthropic → ollama] is actually attempted (no premature
     * short-circuit) — and the terminal error must preserve the last provider's failure as its cause.
     */
    @Test
    void retryableFailuresExhaustTheWholeChainAndPreserveTheLastCause() {
        var openAiReq    = request("gpt-4o-mini");
        var anthropicReq = request(PROPS.anthropicFallbackModel()); // tail "claude-haiku-4-5"
        var ollamaReq    = request(PROPS.ollamaFallbackModel());     // tail "llama3.2"
        var lastError    = new RateLimitException("ollama", PROPS.ollamaFallbackModel(), null);

        when(openAiProvider.complete(openAiReq))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(anthropicReq))
                .thenThrow(new RateLimitException("anthropic", PROPS.anthropicFallbackModel(), null));
        when(ollamaProvider.complete(ollamaReq)).thenThrow(lastError);

        assertThatThrownBy(() -> complete("gpt-4o-mini"))
                .isInstanceOf(dev.pointsman.gateway.exception.AllModelsUnavailableException.class)
                .hasCause(lastError);

        // Every provider in the chain was genuinely attempted.
        verify(openAiProvider).complete(openAiReq);
        verify(anthropicProvider).complete(anthropicReq);
        verify(ollamaProvider).complete(ollamaReq);
    }

    /** A retryable error (rate-limit) should continue the fallback chain. */
    @Test
    void retryableErrorContinuesFallbackChain() {
        var req         = request("gpt-4o-mini");
        var fallbackReq = request(PROPS.anthropicFallbackModel());
        var resp        = dummyResponse(PROPS.anthropicFallbackModel());

        when(openAiProvider.complete(req))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(fallbackReq)).thenReturn(resp);

        assertThat(complete("gpt-4o-mini")).isSameAs(resp);
        verify(anthropicProvider).complete(fallbackReq);
    }

    /**
     * N5 (17 Oct 2026): after a fallback the request's capture names the deployment that SERVED - the provider of the
     * last dispatched send - which is what the ledger row is attributed to, never the registry's owner of the model
     * the caller asked for. Deliberately broken control: without the router's {@code servedProvider} write the capture
     * stays null and this fails.
     */
    @Test
    void n5_theCaptureNamesTheDeploymentThatServedAfterAFallback() {
        var req         = request("gpt-4o-mini");
        var fallbackReq = request(PROPS.anthropicFallbackModel());
        when(openAiProvider.complete(req))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(fallbackReq)).thenReturn(dummyResponse(PROPS.anthropicFallbackModel()));
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();

        router.complete(req, Map.of(), capture, pipeline("gpt-4o-mini"));

        assertThat(capture.servedProvider()).isEqualTo("anthropic");
    }

    @Test
    void n5_aDirectServeNamesItsOwnDeployment() {
        var req = request("gpt-4o-mini");
        when(openAiProvider.complete(req)).thenReturn(dummyResponse("gpt-4o-mini"));
        RoutingOutcome.Capture capture = new RoutingOutcome.Capture();

        router.complete(req, Map.of(), capture, pipeline("gpt-4o-mini"));

        assertThat(capture.servedProvider()).isEqualTo("openai");
    }

    /**
     * A non-retryable error (context window exceeded) must NOT trigger the fallback
     * chain — the same prompt would fail at every other provider for the same reason.
     */
    @Test
    void nonRetryableErrorSkipsFallbackChain() {
        when(openAiProvider.complete(any()))
                .thenThrow(new ContextWindowExceededException("openai", "gpt-4o-mini", null));

        assertThatThrownBy(() -> complete("gpt-4o-mini"))
                .isInstanceOf(RuntimeException.class);

        // Anthropic and Ollama must never be called
        verify(anthropicProvider, never()).complete(any());
        verify(ollamaProvider,    never()).complete(any());
    }

    // ── Intra-provider 404 fallback ────────────────────────────────────────────

    /**
     * A {@link ModelNotFoundException} (404) is retryable, so it cascades to the next candidate. Typo /
     * deprecated / versioned ids are normalised upstream at the front door (see {@code ModelResolverTest}
     * and the controller's {@code X-Resolved-Model}); a 404 that still reaches the router means the model
     * is genuinely unavailable there, so it falls through to the next provider's fallback model.
     */
    @Test
    void modelNotFoundCascadesToTheNextCandidate() {
        var claudeReq = request("claude-haiku-4-5");                  // snapshot → Anthropic primary
        var openAiReq = request(PROPS.openaiFallbackModel());          // "gpt-4o-mini" — next candidate
        var resp      = dummyResponse(PROPS.openaiFallbackModel());

        when(anthropicProvider.complete(claudeReq))
                .thenThrow(new ModelNotFoundException("anthropic", "claude-haiku-4-5", null));
        when(openAiProvider.complete(openAiReq)).thenReturn(resp);

        assertThat(complete("claude-haiku-4-5")).isSameAs(resp);
        verify(anthropicProvider).complete(claudeReq);
        verify(openAiProvider).complete(openAiReq);
    }

    /**
     * ModelNotFoundException from a FALLBACK provider (not the natural provider for the model)
     * should NOT trigger intra-provider retry — the candidate already IS that provider's fallback
     * model, so retrying with the same model would loop; it cascades to Ollama instead.
     */
    @Test
    void modelNotFoundOnFallbackProviderCascadesToNextFallback() {
        var openAiReq    = request("gpt-4o-mini");
        var anthropicReq = request("claude-haiku-4-5");
        var ollamaReq    = request(PROPS.ollamaFallbackModel());
        var resp         = dummyResponse(PROPS.ollamaFallbackModel());

        when(openAiProvider.complete(openAiReq))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(anthropicReq))
                .thenThrow(new ModelNotFoundException("anthropic", "claude-haiku-4-5", null));
        when(ollamaProvider.complete(ollamaReq)).thenReturn(resp);

        assertThat(complete("gpt-4o-mini")).isSameAs(resp);
        verify(ollamaProvider).complete(ollamaReq);
    }

    // ── The removed-legacy invariants (the point of the cleanup) ────────────────

    /**
     * The legacy no-pipeline branch is GONE: a concrete-model request that reaches the router
     * without Gate-1's pipeline context is a broken caller contract and fails loudly — never the
     * old silent supports()-substitution that answered fixture models with gpt-4o-mini.
     *
     * <p>Mutation: re-add a lenient null-tolerant branch in {@code concreteRoute} → this reddens.
     */
    @Test
    void concreteModelWithoutPipelineFailsLoudly() {
        assertThatThrownBy(() -> router.complete(request("gpt-4o-mini")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("without a pipeline context");
    }

    /**
     * A model the pinned snapshot doesn't know is a resolution/routing mismatch (impossible by
     * construction — the route key is outcome-derived from the same snapshot) and fails loudly.
     *
     * <p>Mutation: swallow the null entry and return an empty candidate set → this reddens.
     */
    @Test
    void modelMissingFromPinnedSnapshotFailsLoudly() {
        assertThatThrownBy(() -> router.complete(request("ghost-model-9x"), Map.of(),
                new RoutingOutcome.Capture(), pipeline("ghost-model-9x")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no registry record in the pinned snapshot");
    }

    /** learn-from-direct: observe, with nothing behind it - the router only asks whether it is on. */
    @SuppressWarnings("unchecked")
    static dev.pointsman.gateway.routing.bandit.DirectRequestLearning observingDirectLearning() {
        return new dev.pointsman.gateway.routing.bandit.DirectRequestLearning("observe",
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class),
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class),
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class),
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class),
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    @Test
    void aConcreteModelRequestCarriesTheDirectObservationScopeOnlyWhenLearnFromDirectIsOn() {
        when(openAiProvider.complete(any())).thenReturn(dummyResponse("gpt-4o-mini"));
        RoutingOutcome.Capture off = new RoutingOutcome.Capture();
        router.complete(request("gpt-4o-mini"), Map.of(), off, pipeline("gpt-4o-mini"));
        assertThat(off.routeConstraint()).isNull();                 // default: nothing attached, nothing changes

        router.setDirectLearning(observingDirectLearning());
        RoutingOutcome.Capture on = new RoutingOutcome.Capture();
        assertThat(router.complete(request("gpt-4o-mini"), Map.of(), on, pipeline("gpt-4o-mini")).model())
                .isEqualTo("gpt-4o-mini");                          // the same model serves
        assertThat(on.routeConstraint()).isInstanceOfSatisfying(
                dev.pointsman.gateway.routing.bandit.DirectObservationScope.class, d -> {
                    assertThat(d.taskType()).isNotBlank();
                    assertThat(d.promptTokens()).isPositive();
                });
        assertThat(on.get().decisionId()).isNull();                 // no decision id: nothing can rate it
    }

    @Test
    void caplessRequestIsBoundedBeforeProviderDispatch() {
        var capless = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "Hello")), null, null, false);
        when(openAiProvider.complete(any())).thenReturn(dummyResponse("gpt-4o-mini"));
        router.complete(capless, Map.of(), new RoutingOutcome.Capture(), pipeline("gpt-4o-mini"));
        var captured = org.mockito.ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(openAiProvider).complete(captured.capture());
        assertThat(captured.getValue().maxTokens()).isEqualTo(4096);
        assertThat(capless.maxTokens()).isNull();
    }

    @Test
    void unavailableJournalRefusesSyncBeforeCallingAnyProvider() {
        // V52: the sync path journals a DISPATCH per physical send (no longer an attempt intent per rung).
        var journal = journalMock();
        org.mockito.Mockito.doThrow(
                new dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException(new java.io.IOException("full")))
                .when(journal).beginRequestAndDispatch(any(), any(), any(), any(), any());
        router.setUsageJournal(journal);
        assertThatThrownBy(() -> router.complete(request("gpt-4o-mini"), Map.of(), identifiedCapture(),
                        pipeline("gpt-4o-mini")))
                .isInstanceOf(dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException.class);
        verify(openAiProvider, never()).complete(any());
        verify(anthropicProvider, never()).complete(any());
    }

    // ── V52: one dispatch per physical send (physical-attempt accounting, slice A4) ──

    @Test
    void aRetriedSendMintsTwoDistinctDispatchesAndTheSecondServes() {
        var journal = journalMock();
        var retrying = routerWith(CircuitBreakerRegistry.ofDefaults(),
                productionRetries());
        retrying.setUsageJournal(journal);
        var req = request("gpt-4o-mini");
        when(openAiProvider.complete(req))
                .thenThrow(connectRefused())
                .thenReturn(dummyResponse("gpt-4o-mini"));
        var capture = identifiedCapture();

        retrying.complete(req, Map.of(), capture, pipeline("gpt-4o-mini"));

        var begun = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.times(2)).beginRequestAndDispatch(any(), any(), any(), any(), begun.capture());
        assertThat(begun.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getDispatchId)
                .as("a retried send is its own record, never folded into the first").doesNotHaveDuplicates();
        assertThat(begun.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getSequenceNo)
                .containsExactly(1, 2);
        assertThat(begun.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getTryNo)
                .containsExactly(1, 2);
        assertThat(begun.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getRequestId)
                .containsOnly(capture.requestIdentity().requestId());
        var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.times(2)).settleDispatch(settled.capture());
        assertThat(settled.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getOutcome)
                .as("the refused send never left: NOT_SENT, then the serving send OBSERVED")
                .containsExactly(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.NOT_SENT,
                        dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.OBSERVED);
        assertThat(capture.physicalAttemptId()).as("the request row names the send that served")
                .isEqualTo(begun.getAllValues().get(1).getDispatchId());
        verify(journal, never()).begin(any(), any(), any(), any());
    }

    @Test
    void anOpenBreakerMintsNoDispatchForTheProviderItRefused() {
        var journal = journalMock();
        var breakers = CircuitBreakerRegistry.ofDefaults();
        breakers.circuitBreaker("openai").transitionToForcedOpenState();
        var guarded = routerWith(breakers, NO_WAIT_RETRY);
        guarded.setUsageJournal(journal);
        var fallbackReq = request(PROPS.anthropicFallbackModel());
        when(anthropicProvider.complete(fallbackReq)).thenReturn(dummyResponse(PROPS.anthropicFallbackModel()));

        guarded.complete(request("gpt-4o-mini"), Map.of(), identifiedCapture(), pipeline("gpt-4o-mini"));

        verify(openAiProvider, never()).complete(any());
        var begun = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.times(1)).beginRequestAndDispatch(any(), any(), any(), any(), begun.capture());
        assertThat(begun.getValue().getProvider()).as("a breaker refusal is not a send").isEqualTo("anthropic");
    }

    @Test
    void dispatchSequenceContinuesAcrossAFallbackHop() {
        var journal = journalMock();
        router.setUsageJournal(journal);
        var req = request("gpt-4o-mini");
        var fallbackReq = request(PROPS.anthropicFallbackModel());
        when(openAiProvider.complete(req)).thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(fallbackReq)).thenReturn(dummyResponse(PROPS.anthropicFallbackModel()));

        router.complete(req, Map.of(), identifiedCapture(), pipeline("gpt-4o-mini"));

        var begun = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.times(2)).beginRequestAndDispatch(any(), any(), any(), any(), begun.capture());
        assertThat(begun.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getSequenceNo)
                .containsExactly(1, 2);
        assertThat(begun.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getRungNo)
                .containsExactly(1, 2);
        var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.times(2)).settleDispatch(settled.capture());
        assertThat(settled.getAllValues().get(0).getOutcome())
                .as("the provider answered 429: an error response, not an unknown send")
                .isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.ERROR_RESPONSE);
        assertThat(settled.getAllValues().get(0).getHttpStatus()).isEqualTo(429);
        assertThat(settled.getAllValues().get(1).getOutcome())
                .isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.OBSERVED);
    }

    @Test
    void unavailableJournalDoesNotMarkAStreamAsDispatched() {
        var journal = org.mockito.Mockito.mock(dev.pointsman.gateway.tenancy.UsageJournal.class);
        when(journal.enabled()).thenReturn(true);
        org.mockito.Mockito.doThrow(
                new dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException(new java.io.IOException("full")))
                .when(journal).beginRequestAndDispatch(any(), any(), any(), any(), any());
        router.setUsageJournal(journal);
        var capture = identifiedCapture();
        reactor.test.StepVerifier.create(router.stream(request("gpt-4o-mini"), Map.of(), capture, pipeline("gpt-4o-mini")))
                .expectError(dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException.class)
                .verify(java.time.Duration.ofSeconds(5));
        assertThat(capture.didStartProviderStream()).isFalse();
        verify(openAiProvider, never()).stream(any());
        verify(anthropicProvider, never()).stream(any());
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    @Test
    void providerIoThreadsNeverRunFallbackJournalOrDownstreamSettlement() throws Exception {
        var journal = org.mockito.Mockito.mock(dev.pointsman.gateway.tenancy.UsageJournal.class);
        when(journal.enabled()).thenReturn(true);
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(reactor.core.scheduler.Schedulers.isInNonBlockingThread()).isFalse();
            return null;
        }).when(journal).beginRequestAndDispatch(any(), any(), any(), any(), any());
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(reactor.core.scheduler.Schedulers.isInNonBlockingThread()).isFalse();
            return null;
        }).when(journal).settleDispatch(any());
        router.setUsageJournal(journal);
        when(openAiProvider.stream(any())).thenReturn(reactor.core.publisher.Flux
                .<dev.pointsman.gateway.api.dto.ChatChunk>error(new RateLimitException("openai", "gpt-4o-mini", null))
                .subscribeOn(reactor.core.scheduler.Schedulers.parallel()));
        var chunk = new dev.pointsman.gateway.api.dto.ChatChunk("c", "chat.completion.chunk", 1L,
                PROPS.anthropicFallbackModel(), List.of());
        when(anthropicProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.just(chunk)
                .subscribeOn(reactor.core.scheduler.Schedulers.parallel()));
        var settlementThread = new java.util.concurrent.CompletableFuture<Boolean>();
        reactor.test.StepVerifier.create(router.stream(request("gpt-4o-mini"), Map.of(),
                        identifiedCapture(), pipeline("gpt-4o-mini"))
                .doOnNext(value -> assertThat(reactor.core.scheduler.Schedulers.isInNonBlockingThread()).isFalse())
                .doFinally(signal -> settlementThread.complete(reactor.core.scheduler.Schedulers.isInNonBlockingThread())))
                .expectNext(chunk).expectComplete().verify(java.time.Duration.ofSeconds(5));
        assertThat(settlementThread.get(5, java.util.concurrent.TimeUnit.SECONDS)).isFalse();
        verify(journal, org.mockito.Mockito.times(2)).beginRequestAndDispatch(any(), any(), any(), any(), any());
        verify(journal, org.mockito.Mockito.times(1)).settleDispatch(any());   // the refused send; the serving one settles at the controller
    }

    // ── v1 qualification gate 4, Q04.13 (25 September 2026): a cooling deployment is not sent to ──────────────

    @Test
    void aDeploymentCoolingFromA429IsNotSentToWhileTheLadderHasAnAlternative() {
        when(openAiProvider.complete(any())).thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        var served = dummyResponse(PROPS.anthropicFallbackModel());
        when(anthropicProvider.complete(any())).thenReturn(served);

        for (int i = 0; i < 4; i++) {
            assertThat(complete("gpt-4o-mini")).isSameAs(served);
        }

        verify(openAiProvider, org.mockito.Mockito.times(1)).complete(any());   // the 429 cooled it; three skipped
        verify(anthropicProvider, org.mockito.Mockito.times(4)).complete(any());
    }

    @Test
    void aDeploymentCoolingFromA429IsNotStreamedToWhileTheLadderHasAnAlternative() {
        when(openAiProvider.stream(any())).thenReturn(reactor.core.publisher.Flux
                .<dev.pointsman.gateway.api.dto.ChatChunk>error(new RateLimitException("openai", "gpt-4o-mini", null)));
        var chunk = new dev.pointsman.gateway.api.dto.ChatChunk("c", "chat.completion.chunk", 1L,
                PROPS.anthropicFallbackModel(), List.of());
        when(anthropicProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.just(chunk));

        for (int i = 0; i < 3; i++) {
            reactor.test.StepVerifier.create(router.stream(request("gpt-4o-mini"), Map.of(),
                            new RoutingOutcome.Capture(), pipeline("gpt-4o-mini")))
                    .expectNext(chunk).expectComplete().verify(java.time.Duration.ofSeconds(5));
        }

        verify(openAiProvider, org.mockito.Mockito.times(1)).stream(any());
        verify(anthropicProvider, org.mockito.Mockito.times(3)).stream(any());
    }

    // ── Sync retry (decided 2026-09-14): repeat only a send that never left ──

    /** The retry registry shaped like application.yml. A retry-everything test config is what hid that the
     *  configured class list never matched the mapped exceptions providers actually throw. */
    private static RetryRegistry productionRetries() {
        return RetryRegistry.of(RetryConfig.custom().maxAttempts(2).waitDuration(java.time.Duration.ofMillis(1))
                .retryExceptions(java.io.IOException.class, java.util.concurrent.TimeoutException.class,
                        org.springframework.web.reactive.function.client.WebClientRequestException.class)
                .build());
    }

    /** What OpenAiProvider really throws when the connection is refused: the mapper's typed exception. */
    private static dev.pointsman.gateway.exception.ProviderUnavailableException connectRefused() {
        return new dev.pointsman.gateway.exception.ProviderUnavailableException("openai", "gpt-4o-mini",
                new java.net.ConnectException("Connection refused"));
    }

    @Test
    void onlyASendThatNeverLeftIsRetriedOnTheSameProvider() {
        var journal = journalMock();
        var retrying = routerWith(CircuitBreakerRegistry.ofDefaults(), productionRetries());
        retrying.setUsageJournal(journal);
        var req = request("gpt-4o-mini");
        var fallbackReq = request(PROPS.anthropicFallbackModel());
        when(anthropicProvider.complete(fallbackReq)).thenReturn(dummyResponse(PROPS.anthropicFallbackModel()));

        java.util.Map<String, RuntimeException> failures = new java.util.LinkedHashMap<>();
        failures.put("connect refused", connectRefused());
        failures.put("read timeout", new dev.pointsman.gateway.exception.ProviderTimeoutException("openai", "gpt-4o-mini",
                new java.net.SocketTimeoutException("Read timed out")));
        failures.put("provider 503", new dev.pointsman.gateway.exception.ProviderUnavailableException("openai", "gpt-4o-mini", null));
        java.util.Map<String, Integer> expectedSends = Map.of("connect refused", 2, "read timeout", 1, "provider 503", 1);

        for (var failure : failures.entrySet()) {
            org.mockito.Mockito.clearInvocations(openAiProvider, journal);
            var fresh = routerWith(CircuitBreakerRegistry.ofDefaults(), productionRetries());
            fresh.setUsageJournal(journal);
            // doThrow, not when(): when() would CALL the mock, which still throws the previous iteration's failure.
            org.mockito.Mockito.doThrow(failure.getValue()).when(openAiProvider).complete(req);

            if (failure.getKey().equals("read timeout")) {
                // 13 Nov 2026 (ambiguous-send rule): a read timeout is an UNKNOWN send. It was never retried on the
                // same provider (still pinned by the send count below); it is now not sent to the fallback either.
                // This loop used to let the ladder serve it from anthropic, which certified the duplicate send.
                assertThatThrownBy(() -> fresh.complete(req, Map.of(), identifiedCapture(), pipeline("gpt-4o-mini")))
                        .isInstanceOf(dev.pointsman.gateway.exception.UpstreamOutcomeUnknownException.class);
            } else {
                fresh.complete(req, Map.of(), identifiedCapture(), pipeline("gpt-4o-mini"));
            }

            verify(openAiProvider, org.mockito.Mockito.times(expectedSends.get(failure.getKey()))).complete(req);
            var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
            verify(journal, org.mockito.Mockito.atLeastOnce()).settleDispatch(settled.capture());
            var firstSend = settled.getAllValues().get(0);
            if (failure.getKey().equals("connect refused")) {
                assertThat(firstSend.getOutcome()).as("a typed connect failure proves nothing reached the provider")
                        .isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.NOT_SENT);
                assertThat(firstSend.getHttpStatus()).isNull();
            }
        }
        // the ladder still serves each failure that is not UNKNOWN (connect refused, provider 503); the read timeout stops
        verify(anthropicProvider, org.mockito.Mockito.atLeast(2)).complete(fallbackReq);
    }

    /** The sync twin of the review of e8a52182's terminal-path finding: an Error skipped catch (RuntimeException)
     *  at the send and catch (Exception) in the ladder loop, stranding the dispatch intent and the reservation. */
    @Test
    void anErrorThrownByASyncSendSettlesItsDispatchAndReleasesItsReservation() {
        var journal = journalMock();
        router.setUsageJournal(journal);
        var gate = new RecordingGate();
        when(openAiProvider.complete(any())).thenThrow(new StackOverflowError("simulated provider-layer Error"));

        assertThatThrownBy(() -> router.complete(request("gpt-4o-mini"), Map.of(), identifiedCapture(),
                pipeline("gpt-4o-mini"), null, gate))
                .as("an Error is surfaced, never laddered")
                .isInstanceOf(StackOverflowError.class);

        var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal).settleDispatch(settled.capture());
        assertThat(settled.getValue().getOutcome()).as("the send may have left: settled UNKNOWN, not left an intent")
                .isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN);
        assertThat(gate.calls).as("the model reservation is released, never stranded").containsExactly("release");
        verify(anthropicProvider, never()).complete(any());
    }

    // ── Delivery fact (review of budget-recovery revision 4): a started subscription is not a delivered send ──

    private static dev.pointsman.gateway.exception.ProviderUnavailableException refusedAt(String provider, String model) {
        return new dev.pointsman.gateway.exception.ProviderUnavailableException(provider, model,
                new java.net.ConnectException("Connection refused"));
    }

    @Test
    void aStreamWhoseEverySendIsRefusedIsNotSentAndNeverPossiblyDelivered() {
        var journal = journalMock();
        router.setUsageJournal(journal);
        when(openAiProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.error(refusedAt("openai", "gpt-4o-mini")));
        when(anthropicProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.error(refusedAt("anthropic", "m")));
        when(ollamaProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.error(refusedAt("ollama", "m")));
        var capture = identifiedCapture();

        reactor.test.StepVerifier.create(router.stream(request("gpt-4o-mini"), Map.of(), capture, pipeline("gpt-4o-mini")))
                .expectError().verify(java.time.Duration.ofSeconds(5));

        var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.atLeastOnce()).settleDispatch(settled.capture());
        assertThat(settled.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getOutcome)
                .as("every refused send is proven not sent").containsOnly(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.NOT_SENT);
        assertThat(settled.getAllValues()).allSatisfy(d -> assertThat(d.getHttpStatus()).isNull());
        assertThat(capture.didStartProviderStream()).as("a subscription started").isTrue();
        assertThat(capture.possiblyDelivered()).as("but nothing left the gateway, so nothing is charged").isFalse();
    }

    @Test
    void aStreamWithARefusedSendThenAnOtherFailureIsPossiblyDelivered() {
        var journal = journalMock();
        router.setUsageJournal(journal);
        when(openAiProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.error(refusedAt("openai", "gpt-4o-mini")));
        when(anthropicProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.error(
                new dev.pointsman.gateway.exception.ProviderTimeoutException("anthropic", "m",
                        new java.net.SocketTimeoutException("Read timed out"))));
        when(ollamaProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.error(refusedAt("ollama", "m")));
        var capture = identifiedCapture();

        reactor.test.StepVerifier.create(router.stream(request("gpt-4o-mini"), Map.of(), capture, pipeline("gpt-4o-mini")))
                .expectError().verify(java.time.Duration.ofSeconds(5));

        var settled = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.atLeastOnce()).settleDispatch(settled.capture());
        assertThat(settled.getAllValues()).extracting(dev.pointsman.gateway.tenancy.ProviderDispatch::getOutcome)
                .contains(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.NOT_SENT,
                        dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN);
        assertThat(capture.possiblyDelivered()).as("the timed-out send may have left, so the stream is chargeable")
                .isTrue();
    }

    // ── Phase B, slice B1: each physical send carries its own dispatch id to the provider ──

    @Test
    void eachSyncTryCarriesItsOwnDispatchIdToTheProvider() {
        var journal = journalMock();
        var retrying = routerWith(CircuitBreakerRegistry.ofDefaults(),
                productionRetries());
        retrying.setUsageJournal(journal);
        var req = request("gpt-4o-mini");
        List<String> carried = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(openAiProvider.complete(req)).thenAnswer(call -> {
            carried.add(dev.pointsman.gateway.proxy.DispatchHeader.currentSyncId());
            if (carried.size() == 1) {
                throw connectRefused();
            }
            return dummyResponse("gpt-4o-mini");
        });

        retrying.complete(req, Map.of(), identifiedCapture(), pipeline("gpt-4o-mini"));

        var begun = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.times(2)).beginRequestAndDispatch(any(), any(), any(), any(), begun.capture());
        assertThat(carried).as("each try carries the id of the dispatch row that records it")
                .containsExactly(begun.getAllValues().get(0).getDispatchId().toString(),
                        begun.getAllValues().get(1).getDispatchId().toString());
        assertThat(dev.pointsman.gateway.proxy.DispatchHeader.currentSyncId())
                .as("nothing on this thread inherits it after the send").isNull();
    }

    @Test
    void aStreamCarriesItsDispatchIdOnTheProviderFluxAndTheSettingOffCarriesNothing() {
        var journal = journalMock();
        router.setUsageJournal(journal);
        var chunk = new dev.pointsman.gateway.api.dto.ChatChunk("c", "chat.completion.chunk", 1L, "gpt-4o-mini", List.of());
        List<String> carried = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(openAiProvider.stream(any())).thenAnswer(call -> reactor.core.publisher.Flux.deferContextual(ctx -> {
            carried.add(ctx.getOrDefault(dev.pointsman.gateway.proxy.DispatchHeader.CONTEXT_KEY, "<absent>"));
            return reactor.core.publisher.Flux.just(chunk);
        }));

        var capture = identifiedCapture();
        reactor.test.StepVerifier.create(router.stream(request("gpt-4o-mini"), Map.of(), capture, pipeline("gpt-4o-mini")))
                .expectNext(chunk).verifyComplete();
        router.setDispatchHeaderEnabled(false);
        reactor.test.StepVerifier.create(router.stream(request("gpt-4o-mini"), Map.of(), identifiedCapture(), pipeline("gpt-4o-mini")))
                .expectNext(chunk).verifyComplete();
        when(openAiProvider.complete(any())).thenAnswer(call -> {
            carried.add(String.valueOf(dev.pointsman.gateway.proxy.DispatchHeader.currentSyncId()));
            return dummyResponse("gpt-4o-mini");
        });
        router.complete(request("gpt-4o-mini"), Map.of(), identifiedCapture(), pipeline("gpt-4o-mini"));

        var begun = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(journal, org.mockito.Mockito.atLeast(1)).beginRequestAndDispatch(any(), any(), any(), any(), begun.capture());
        assertThat(carried).as("on: the stream carries its dispatch id; off: neither path carries anything")
                .containsExactly(begun.getAllValues().get(0).getDispatchId().toString(), "<absent>", "null");
    }

    // ── Review of e8a52182: every started stream dispatch has a terminal path, with zero chunks too ──

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path journalDirectory;
    private final dev.pointsman.gateway.tenancy.UsageEventRepository usageRows =
            org.mockito.Mockito.mock(dev.pointsman.gateway.tenancy.UsageEventRepository.class);
    private final dev.pointsman.gateway.tenancy.ProviderDispatchRepository dispatchRows =
            org.mockito.Mockito.mock(dev.pointsman.gateway.tenancy.ProviderDispatchRepository.class);

    /** A real journal at a limit of ONE request, so a request that leaks its slot refuses the next one. */
    private dev.pointsman.gateway.tenancy.UsageJournal realJournalAtLimitOne() throws Exception {
        var journal = new dev.pointsman.gateway.tenancy.UsageJournal(usageRows,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), journalDirectory.toString(), 1);
        journal.setDispatchRepository(dispatchRows);
        router.setUsageJournal(journal);
        return journal;
    }

    /** The production-shaped pipeline WITH the caller's identity, which the durable request intent requires. */
    private static PipelineContext identifiedPipeline(String model) {
        RegistrySnapshot snapshot = REGISTRY.snapshot();
        EffectiveAllowSet allowSet = new EffectiveAllowSetCalculator(true).compute(anonBundle(), snapshot);
        return new PipelineContext(snapshot, allowSet, Requirements.none(),
                new ResolutionOutcome.Target(model, ResolutionOutcome.Reason.EXACT,
                        new ResolutionOutcome.Disclosure(model, model, List.of(ResolutionOutcome.Reason.EXACT))),
                ContextAdmissionPolicy.PROVIDER_COMPATIBLE, 4096, anonBundle());
    }

    /** Stands in for the controller's request row, which settles the request intent (no Spring context here). */
    private static void settleRequestRow(dev.pointsman.gateway.tenancy.UsageJournal journal, RoutingOutcome.Capture capture) {
        var row = new dev.pointsman.gateway.tenancy.UsageEvent(null, null, null, java.util.UUID.randomUUID(),
                "gpt-4o-mini", "openai", 0, 0, 0, BigDecimal.ZERO, false, null, 200, null, 1L, null, "UPSTREAM",
                capture.physicalAttemptId(), "UNKNOWN");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(row, "requestIdentity",
                capture.requestIdentity().requestId(), null);
        journal.append(row);
    }

    /** Records what the router did with the model reservation. */
    private static final class RecordingGate implements dev.pointsman.gateway.ratelimit.BudgetGate {
        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        @Override public List<dev.pointsman.gateway.routing.strategy.RouteCandidate> filterAffordable(
                List<dev.pointsman.gateway.routing.strategy.RouteCandidate> c, boolean t) { return c; }
        @Override public Attempt reserve(String model) {
            return new Attempt() {
                @Override public boolean allowed() { return true; }
                @Override public void reconcile(long p, long c) { calls.add("reconcile"); }
                @Override public void markServingDeferred() { calls.add("serving-deferred"); }
                @Override public void release() { calls.add("release"); }
            };
        }
        @Override public void reconcileServing(long p, long c) { }
        @Override public java.util.Optional<BigDecimal> remaining() { return java.util.Optional.empty(); }
        @Override public BigDecimal cheapestEstCost(List<String> models) { return BigDecimal.ZERO; }
    }

    private reactor.core.publisher.Flux<dev.pointsman.gateway.api.dto.ChatChunk> streamThrough(
            RoutingOutcome.Capture capture, RecordingGate gate) {
        return router.stream(new ChatCompletionRequest("gpt-4o-mini",
                        List.of(new ChatMessage("user", "Hello")), 64, null, true),
                Map.of(), capture, identifiedPipeline("gpt-4o-mini"), null, gate);
    }

    @Test
    void aCancelBeforeTheFirstChunkSettlesAndPublishesItsDispatchWithoutARestart() throws Exception {
        var journal = realJournalAtLimitOne();
        when(openAiProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.never());   // sent; nothing returns
        for (int request = 0; request < 3; request++) {   // a leaked slot would refuse the second request
            var capture = identifiedCapture();
            var gate = new RecordingGate();
            reactor.test.StepVerifier.create(streamThrough(capture, gate))
                    .expectSubscription()
                    .thenAwait(java.time.Duration.ofMillis(50))
                    .thenCancel()
                    .verify(java.time.Duration.ofSeconds(5));

            assertThat(gate.calls).as("the reservation goes to the serving reconcile (prompt estimate), never stranded")
                    .containsExactly("serving-deferred");
            settleRequestRow(journal, capture);
            journal.replay();   // the scheduled replay, no restart
            assertThat(journal.pending()).as("request %d fully delivered", request).isZero();
        }
        var published = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(dispatchRows, org.mockito.Mockito.times(3)).saveAndFlush(published.capture());
        assertThat(published.getAllValues()).allSatisfy(d -> {
            assertThat(d.getOutcome()).isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN);
            assertThat(d.isStreaming()).isTrue();
            assertThat(d.getPromptTokens()).as("unknown is not zero").isNull();
            assertThat(d.getCostUsd()).as("unknown is not zero").isNull();
        });
        verify(anthropicProvider, never()).stream(any());
    }

    @Test
    void aCleanEmptyCompletionSettlesAndPublishesItsDispatchAndHandsTheReservationToTheServingReconcile() throws Exception {
        var journal = realJournalAtLimitOne();
        when(openAiProvider.stream(any())).thenReturn(reactor.core.publisher.Flux.empty());
        for (int request = 0; request < 3; request++) {
            var capture = identifiedCapture();
            var gate = new RecordingGate();
            reactor.test.StepVerifier.create(streamThrough(capture, gate))
                    .expectComplete().verify(java.time.Duration.ofSeconds(5));
            assertThat(gate.calls)
                    .as("settled BEFORE onComplete reaches the controller, whose doFinally charges the prompt estimate "
                            + "through the serving reconcile (D-A5 as revised): not released, not stranded")
                    .containsExactly("serving-deferred");
            assertThat(capture.servingDispatch()).as("no chunk: nothing served").isNull();
            settleRequestRow(journal, capture);
            journal.replay();
            assertThat(journal.pending()).as("request %d fully delivered", request).isZero();
        }
        var published = org.mockito.ArgumentCaptor.forClass(dev.pointsman.gateway.tenancy.ProviderDispatch.class);
        verify(dispatchRows, org.mockito.Mockito.times(3)).saveAndFlush(published.capture());
        assertThat(published.getAllValues()).allSatisfy(d -> {
            assertThat(d.getOutcome()).isEqualTo(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN);
            assertThat(d.getHttpStatus()).as("a response was seen; its usage was not").isEqualTo(200);
            assertThat(d.getCompletionTokens()).isNull();
        });
    }

    private static dev.pointsman.gateway.tenancy.UsageJournal journalMock() {
        var journal = org.mockito.Mockito.mock(dev.pointsman.gateway.tenancy.UsageJournal.class);
        when(journal.enabled()).thenReturn(true);
        return journal;
    }

    /** A capture carrying a gateway request identity, as the controller supplies on the request thread. */
    private static RoutingOutcome.Capture identifiedCapture() {
        var capture = new RoutingOutcome.Capture();
        capture.requestIdentity(new dev.pointsman.gateway.tenancy.RequestIdentity(java.util.UUID.randomUUID(), null));
        return capture;
    }

    private static ChatCompletionRequest request(String model) {
        return new ChatCompletionRequest(
                model,
                List.of(new ChatMessage("user", "Hello")),
                4096, null, false);
    }

    private static ChatCompletionResponse dummyResponse(String model) {
        return new ChatCompletionResponse(
                "id-test", "chat.completion", 1700000000L, model,
                List.of(new dev.pointsman.gateway.api.dto.ChatChoice(
                        0,
                        new ChatMessage("assistant", "Hi there"),
                        "stop")),
                new dev.pointsman.gateway.api.dto.Usage(10, 5, 15));
    }

    // ── fast-refusal v6: a decided refusal reads no cooldown ────────────────────

    /** A gate whose verdict refuses every model (the real one: UNRECORDED). reserve() throws too, as the real gate's does. */
    private static final class DecidedGate implements dev.pointsman.gateway.ratelimit.BudgetGate {
        final java.util.concurrent.atomic.AtomicInteger reserves = new java.util.concurrent.atomic.AtomicInteger();
        @Override public void refuseIfDecided() {
            throw new dev.pointsman.gateway.exception.AdmissionUnrecordedException("decided (test)");
        }
        @Override public List<dev.pointsman.gateway.routing.strategy.RouteCandidate> filterAffordable(
                List<dev.pointsman.gateway.routing.strategy.RouteCandidate> c, boolean t) { return c; }
        @Override public Attempt reserve(String model) {
            reserves.incrementAndGet();
            throw new dev.pointsman.gateway.exception.AdmissionUnrecordedException("decided (test)");
        }
        @Override public void reconcileServing(long p, long c) { }
        @Override public java.util.Optional<BigDecimal> remaining() { return java.util.Optional.empty(); }
        @Override public BigDecimal cheapestEstCost(List<String> models) { return BigDecimal.ZERO; }
    }

    /** Wired as production wires it: the credential pool reads the same cooldown cache (its candidate check is the read
     *  stage 159 traced, 'openai:gpt-load'), and so does the ladder. The default pool reads none, which made a first
     *  version of these tests vacuous; the control below is what caught it. */
    private ModelRouter routerWithCooldown(dev.pointsman.gateway.routing.CooldownCache cooldown) {
        ModelRouter r = new ModelRouter(
                List.of(openAiProvider, anthropicProvider, ollamaProvider),
                CircuitBreakerRegistry.ofDefaults(), NO_WAIT_RETRY, NO_GROUPS, STRATEGY_REGISTRY,
                new DeploymentRegistry(), EMPTY_CHAIN, NO_OP_HEALTH, cooldown,
                null, null, null,
                TestLadders.ladder(NO_GROUPS, cooldown));
        r.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);   // ladder mechanics (see RepeatPolicies)
        r.setProviderCredentialPool(dev.pointsman.gateway.routing.ProviderCredentialPool.deploymentOnly(cooldown));
        return r;
    }

    @Test
    void aDecidedSyncRefusalIsRaisedBeforeAnyCooldownReadOrProviderCall() {
        var cooldown = org.mockito.Mockito.spy(freshCooldown());
        var gate = new DecidedGate();
        assertThatThrownBy(() -> routerWithCooldown(cooldown).complete(request("gpt-4o-mini"), Map.of(),
                new RoutingOutcome.Capture(), pipeline("gpt-4o-mini"), null, gate))
                .isInstanceOf(dev.pointsman.gateway.exception.AdmissionUnrecordedException.class);
        verify(cooldown, never()).isOnCooldown(any());
        verify(openAiProvider, never()).complete(any());
        assertThat(gate.reserves.get()).as("raised before the ladder's first reserve").isZero();
    }

    @Test
    void aDecidedStreamRefusalIsTheFluxErrorBeforeAnyCooldownReadOrProviderCall() {
        var cooldown = org.mockito.Mockito.spy(freshCooldown());
        var gate = new DecidedGate();
        var flux = routerWithCooldown(cooldown).stream(new ChatCompletionRequest("gpt-4o-mini",
                        List.of(new ChatMessage("user", "Hello")), 64, null, true),
                Map.of(), new RoutingOutcome.Capture(), pipeline("gpt-4o-mini"), null, gate);
        reactor.test.StepVerifier.create(flux)
                .expectError(dev.pointsman.gateway.exception.AdmissionUnrecordedException.class)
                .verify(java.time.Duration.ofSeconds(5));
        verify(cooldown, never()).isOnCooldown(any());
        verify(openAiProvider, never()).stream(any());
        assertThat(gate.reserves.get()).isZero();
    }

    /** Control (passes before and after v6): an undecided gate still routes, and routing reads the cooldown, so the
     *  never() above cannot pass vacuously. */
    @Test
    void anUndecidedGateStillRoutesAndReadsTheCooldown() {
        var cooldown = org.mockito.Mockito.spy(freshCooldown());
        var req = request("gpt-4o-mini");
        when(openAiProvider.complete(req)).thenReturn(dummyResponse("gpt-4o-mini"));
        routerWithCooldown(cooldown).complete(req, Map.of(), new RoutingOutcome.Capture(), pipeline("gpt-4o-mini"), null,
                new RecordingGate());
        verify(cooldown, org.mockito.Mockito.atLeastOnce()).isOnCooldown(any());
    }
}
