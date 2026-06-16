package io.illg.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.config.ModelAliasProperties;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.exception.ContextWindowExceededException;
import io.illg.gateway.exception.ModelNotFoundException;
import io.illg.gateway.exception.RateLimitException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Unit tests for provider selection and fallback chain logic in {@link ModelRouter}.
 *
 * <p>All three providers are mocked. Routing decisions come from a real
 * {@link StaticRulesRouter} built from an in-memory {@link RoutingProperties} —
 * this exercises the YAML → compiled-pattern pipeline without a Spring context.
 *
 * <p>LENIENT strictness is kept because {@link LlmProvider#supports} stubs are
 * needed for model-substitution in the fallback path, but not every test triggers
 * a fallback.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ModelRouterTest {

    @Mock LlmProvider openAiProvider;
    @Mock LlmProvider anthropicProvider;
    @Mock LlmProvider ollamaProvider;

    ModelRouter router;

    private static final ProviderProperties PROPS = new ProviderProperties(
            "gpt-4o-mini", "claude-haiku-4-5", "llama3.2");

    /** No-op resolver — tests that don't exercise alias logic use this. */
    private static final ModelAliasResolver NO_OP_RESOLVER =
            new ModelAliasResolver(new ModelAliasProperties(Map.of()));

    /** Resolver with a couple of known aliases for alias-specific tests. */
    private static final ModelAliasResolver ALIAS_RESOLVER =
            new ModelAliasResolver(new ModelAliasProperties(Map.of(
                    "claude-3-haiku-20240307", "claude-haiku-4-5",
                    "gpt-4",                  "gpt-4o"
            )));

    /**
     * Real StaticRulesRouter built from in-memory properties — tests the full
     * YAML → compiled-pattern → provider-name pipeline.
     */
    private static final RouterStrategy ROUTER_STRATEGY = new StaticRulesRouter(
            new RoutingProperties(
                    List.of(
                            new RoutingProperties.RoutingRule("openai",    List.of("^gpt-", "^o[13]-", "^chatgpt-")),
                            new RoutingProperties.RoutingRule("anthropic", List.of("^claude-")),
                            new RoutingProperties.RoutingRule("ollama",    List.of("^llama", "^mistral", "^phi"))
                    ),
                    "openai"   // default provider
            )
    );

    /**
     * No-wait retry: each provider is tried once before failing over.
     */
    private static final RetryRegistry NO_WAIT_RETRY =
            RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build());

    @BeforeEach
    void setUp() {
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        when(ollamaProvider.name()).thenReturn("ollama");

        // supports() is used only for model-substitution during fallback (not for routing).
        when(openAiProvider.supports(any())).thenAnswer(i -> {
            String m = ((String) i.getArgument(0)).toLowerCase();
            return m.startsWith("gpt-") || m.startsWith("o1-") || m.startsWith("o3-");
        });
        when(anthropicProvider.supports(any())).thenAnswer(i ->
                ((String) i.getArgument(0)).toLowerCase().startsWith("claude-"));
        when(ollamaProvider.supports(any())).thenAnswer(i -> {
            String m = ((String) i.getArgument(0)).toLowerCase();
            return m.startsWith("llama") || m.startsWith("mistral") || m.startsWith("phi");
        });

        router = new ModelRouter(
                List.of(openAiProvider, anthropicProvider, ollamaProvider),
                ROUTER_STRATEGY,
                CircuitBreakerRegistry.ofDefaults(),
                NO_WAIT_RETRY,
                PROPS,
                NO_OP_RESOLVER);
    }

    // ── Provider selection via StaticRulesRouter ───────────────────────────────

    @Test
    void routesGptToOpenAi() {
        var req  = request("gpt-4o-mini");
        var resp = dummyResponse("gpt-4o-mini");
        when(openAiProvider.complete(req)).thenReturn(resp);

        assertThat(router.complete(req)).isSameAs(resp);
        verify(anthropicProvider, never()).complete(any());
        verify(ollamaProvider,    never()).complete(any());
    }

    @Test
    void routesO1ToOpenAi() {
        var req  = request("o1-preview");
        var resp = dummyResponse("o1-preview");
        when(openAiProvider.complete(req)).thenReturn(resp);

        assertThat(router.complete(req)).isSameAs(resp);
        verify(anthropicProvider, never()).complete(any());
    }

    @Test
    void routesClaudeToAnthropic() {
        var req  = request("claude-haiku-4-5");
        var resp = dummyResponse("claude-haiku-4-5");
        when(anthropicProvider.complete(req)).thenReturn(resp);

        assertThat(router.complete(req)).isSameAs(resp);
        verify(openAiProvider,  never()).complete(any());
        verify(ollamaProvider,  never()).complete(any());
    }

    @Test
    void routesLlamaToOllama() {
        var req  = request("llama3.2");
        var resp = dummyResponse("llama3.2");
        when(ollamaProvider.complete(req)).thenReturn(resp);

        assertThat(router.complete(req)).isSameAs(resp);
        verify(openAiProvider,    never()).complete(any());
        verify(anthropicProvider, never()).complete(any());
    }

    /**
     * An unknown model falls back to the default provider (openai) per YAML config.
     * Because OpenAI's {@code supports()} returns false for "unknown-model-xyz",
     * the model is substituted with the configured openai fallback model ("gpt-4o-mini").
     */
    @Test
    void unknownModelDefaultsToOpenAiWithFallbackModel() {
        var effectiveReq = request(PROPS.openaiFallbackModel());  // "gpt-4o-mini"
        var resp         = dummyResponse(PROPS.openaiFallbackModel());
        when(openAiProvider.complete(effectiveReq)).thenReturn(resp);

        assertThat(router.complete(request("unknown-model-xyz"))).isSameAs(resp);
    }

    // ── Fallback chain ─────────────────────────────────────────────────────────

    @Test
    void fallsBackToAnthropicWhenOpenAiFails() {
        var req         = request("gpt-4o-mini");
        var fallbackReq = request(PROPS.anthropicFallbackModel());  // "claude-haiku-4-5"
        var resp        = dummyResponse(PROPS.anthropicFallbackModel());

        when(openAiProvider.complete(req)).thenThrow(new RuntimeException("OpenAI 429"));
        when(anthropicProvider.complete(fallbackReq)).thenReturn(resp);

        assertThat(router.complete(req)).isSameAs(resp);
        verify(anthropicProvider).complete(fallbackReq);
    }

    @Test
    void throwsWhenAllProvidersFail() {
        when(openAiProvider.complete(any())).thenThrow(new RuntimeException("OpenAI down"));
        when(anthropicProvider.complete(any())).thenThrow(new RuntimeException("Anthropic down"));
        when(ollamaProvider.complete(any())).thenThrow(new RuntimeException("Ollama down"));

        assertThatThrownBy(() -> router.complete(request("gpt-4o-mini")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("All providers exhausted");
    }

    /**
     * A-6: when every provider fails with a RETRYABLE error, the chain must be fully exhausted —
     * each provider in [openai → anthropic → ollama] is actually attempted (no premature
     * short-circuit) — and the terminal error must preserve the last provider's failure as its cause.
     */
    @Test
    void retryableFailuresExhaustTheWholeChainAndPreserveTheLastCause() {
        var openAiReq    = request("gpt-4o-mini");
        var anthropicReq = request(PROPS.anthropicFallbackModel()); // substituted "claude-haiku-4-5"
        var ollamaReq    = request(PROPS.ollamaFallbackModel());     // substituted "llama3.2"
        var lastError    = new RateLimitException("ollama", PROPS.ollamaFallbackModel(), null);

        when(openAiProvider.complete(openAiReq))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(anthropicReq))
                .thenThrow(new RateLimitException("anthropic", PROPS.anthropicFallbackModel(), null));
        when(ollamaProvider.complete(ollamaReq)).thenThrow(lastError);

        assertThatThrownBy(() -> router.complete(openAiReq))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("All providers exhausted")
                .hasCause(lastError); // the last failure is not swallowed

        // Every provider in the chain was genuinely attempted.
        verify(openAiProvider).complete(openAiReq);
        verify(anthropicProvider).complete(anthropicReq);
        verify(ollamaProvider).complete(ollamaReq);
    }

    /**
     * A retryable error (rate-limit) should continue the fallback chain.
     */
    @Test
    void retryableErrorContinuesFallbackChain() {
        var req         = request("gpt-4o-mini");
        var fallbackReq = request(PROPS.anthropicFallbackModel());
        var resp        = dummyResponse(PROPS.anthropicFallbackModel());

        when(openAiProvider.complete(req))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        when(anthropicProvider.complete(fallbackReq)).thenReturn(resp);

        assertThat(router.complete(req)).isSameAs(resp);
        verify(anthropicProvider).complete(fallbackReq);
    }

    /**
     * A non-retryable error (context window exceeded) must NOT trigger the fallback
     * chain — the same prompt would fail at every other provider for the same reason.
     */
    @Test
    void nonRetryableErrorSkipsFallbackChain() {
        when(openAiProvider.complete(any()))
                .thenThrow(new ContextWindowExceededException("openai", "gpt-4o-mini", null));

        assertThatThrownBy(() -> router.complete(request("gpt-4o-mini")))
                .isInstanceOf(RuntimeException.class);

        // Anthropic and Ollama must never be called
        verify(anthropicProvider, never()).complete(any());
        verify(ollamaProvider,    never()).complete(any());
    }

    // ── selectPrimary via RouterStrategy ──────────────────────────────────────

    @Test
    void selectPrimaryPicksCorrectProvider() {
        assertThat(router.selectPrimary("gpt-4o-mini").name()).isEqualTo("openai");
        assertThat(router.selectPrimary("claude-opus-4-5").name()).isEqualTo("anthropic");
        assertThat(router.selectPrimary("mistral").name()).isEqualTo("ollama");
    }

    // ── Alias resolution ───────────────────────────────────────────────────────

    /**
     * A deprecated Anthropic model ID is resolved to the canonical form before routing.
     * The effective request sent to the provider uses the canonical model name.
     */
    @Test
    void deprecatedModelAliasIsResolvedBeforeRouting() {
        var aliasRouter = new ModelRouter(
                List.of(openAiProvider, anthropicProvider, ollamaProvider),
                ROUTER_STRATEGY,
                CircuitBreakerRegistry.ofDefaults(),
                NO_WAIT_RETRY,
                PROPS,
                ALIAS_RESOLVER);

        // Client sends the old deprecated name
        var clientReq     = request("claude-3-haiku-20240307");
        // Anthropic receives the canonical name
        var canonicalReq  = request("claude-haiku-4-5");
        var resp          = dummyResponse("claude-haiku-4-5");

        when(anthropicProvider.complete(canonicalReq)).thenReturn(resp);

        assertThat(aliasRouter.complete(clientReq)).isSameAs(resp);
        // Must be called with the canonical model, not the deprecated name
        verify(anthropicProvider).complete(canonicalReq);
        verify(openAiProvider,  never()).complete(any());
        verify(ollamaProvider,  never()).complete(any());
    }

    @Test
    void gpt4AliasIsResolvedToGpt4o() {
        var aliasRouter = new ModelRouter(
                List.of(openAiProvider, anthropicProvider, ollamaProvider),
                ROUTER_STRATEGY,
                CircuitBreakerRegistry.ofDefaults(),
                NO_WAIT_RETRY,
                PROPS,
                ALIAS_RESOLVER);

        var canonicalReq = request("gpt-4o");
        var resp         = dummyResponse("gpt-4o");
        when(openAiProvider.complete(canonicalReq)).thenReturn(resp);

        assertThat(aliasRouter.complete(request("gpt-4"))).isSameAs(resp);
        verify(openAiProvider).complete(canonicalReq);
    }

    // ── Intra-provider 404 fallback ────────────────────────────────────────────

    /**
     * When Anthropic returns 404 for a claude-* model (e.g. a typo like
     * "claude-haiku-4-5-6"), the router retries on Anthropic with the configured
     * fallback model ("claude-haiku-4-5") BEFORE cascading to Ollama or OpenAI.
     * The client sees a successful response from Anthropic.
     */
    @Test
    void modelNotFoundOnNaturalProviderRetriesWithSameProviderFallback() {
        var typoReq    = request("claude-haiku-4-5-6");     // not a real model
        var fallbackReq = request("claude-haiku-4-5");       // provider fallback model
        var resp        = dummyResponse("claude-haiku-4-5");

        // Anthropic rejects the typo model
        when(anthropicProvider.complete(typoReq))
                .thenThrow(new ModelNotFoundException("anthropic", "claude-haiku-4-5-6", null));
        // Anthropic accepts the fallback model
        when(anthropicProvider.complete(fallbackReq)).thenReturn(resp);

        assertThat(router.complete(typoReq)).isSameAs(resp);

        // Must stay on Anthropic — must NOT cascade to Ollama or OpenAI
        verify(anthropicProvider).complete(typoReq);
        verify(anthropicProvider).complete(fallbackReq);
        verify(ollamaProvider,   never()).complete(any());
        verify(openAiProvider,   never()).complete(any());
    }

    /**
     * When the intra-provider retry also fails (e.g. the fallback model itself
     * is rate-limited), the router cascades to the next provider as normal.
     *
     * <p>The providers list is [openai, anthropic, ollama], so the primary for
     * a {@code claude-*} request is Anthropic.  The fallback chain after Anthropic
     * is [openai, ollama] in that order.  OpenAI receives the substituted
     * {@code gpt-4o-mini} and succeeds here.
     */
    @Test
    void sameProviderRetryFailureCascadesToNextProvider() {
        var typoReq     = request("claude-haiku-4-5-6");
        var fallbackReq = request("claude-haiku-4-5");         // Anthropic retry
        var openAiReq   = request(PROPS.openaiFallbackModel()); // "gpt-4o-mini" — next in chain
        var resp        = dummyResponse(PROPS.openaiFallbackModel());

        when(anthropicProvider.complete(typoReq))
                .thenThrow(new ModelNotFoundException("anthropic", "claude-haiku-4-5-6", null));
        when(anthropicProvider.complete(fallbackReq))
                .thenThrow(new RateLimitException("anthropic", "claude-haiku-4-5", null));
        // OpenAI is the next provider in the list after Anthropic; it gets its fallback model
        when(openAiProvider.complete(openAiReq)).thenReturn(resp);

        assertThat(router.complete(typoReq)).isSameAs(resp);

        verify(anthropicProvider).complete(typoReq);
        verify(anthropicProvider).complete(fallbackReq);
        verify(openAiProvider).complete(openAiReq);
        verify(ollamaProvider, never()).complete(any());
    }

    /**
     * ModelNotFoundException from a FALLBACK provider (not the natural provider
     * for the model) should NOT trigger intra-provider retry — the model was
     * already substituted, so retrying with the same model would loop.
     */
    @Test
    void modelNotFoundOnFallbackProviderCascadesToNextFallback() {
        // OpenAI fails with rate-limit → Anthropic is next fallback
        // Anthropic's fallback model (claude-haiku-4-5) is not found
        // → should cascade to Ollama without infinite retry
        var openAiReq    = request("gpt-4o-mini");
        var anthropicReq = request("claude-haiku-4-5");    // substituted; anthropic supports this
        var ollamaReq    = request(PROPS.ollamaFallbackModel());
        var resp         = dummyResponse(PROPS.ollamaFallbackModel());

        when(openAiProvider.complete(openAiReq))
                .thenThrow(new RateLimitException("openai", "gpt-4o-mini", null));
        // anthropic "supports" claude-haiku-4-5 → triggers same-provider retry
        // but we want to test that a successful same-provider retry is returned
        // (this is implicitly tested by the "retries with same provider fallback" test above)
        // Here we test the case where anthropic is the *fallback* provider and fails
        when(anthropicProvider.complete(anthropicReq))
                .thenThrow(new ModelNotFoundException("anthropic", "claude-haiku-4-5", null));
        // The intra-provider retry would use "claude-haiku-4-5" again (same model),
        // which would create an infinite loop. The guard condition
        //   !fallback.equals(effectiveReq.model())
        // prevents this: the retry is SKIPPED when the effective model already IS
        // the fallback model. So we cascade to Ollama directly.
        when(ollamaProvider.complete(ollamaReq)).thenReturn(resp);

        assertThat(router.complete(openAiReq)).isSameAs(resp);
        verify(ollamaProvider).complete(ollamaReq);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static ChatCompletionRequest request(String model) {
        return new ChatCompletionRequest(
                model,
                List.of(new ChatMessage("user", "Hello")),
                null, null, false);
    }

    private static ChatCompletionResponse dummyResponse(String model) {
        return new ChatCompletionResponse(
                "id-test", "chat.completion", 1700000000L, model,
                List.of(new io.illg.gateway.api.dto.ChatChoice(
                        0,
                        new ChatMessage("assistant", "Hi there"),
                        "stop")),
                new io.illg.gateway.api.dto.Usage(10, 5, 15));
    }
}
