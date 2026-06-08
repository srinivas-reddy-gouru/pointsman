package io.illg.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.exception.ContextWindowExceededException;
import io.illg.gateway.exception.RateLimitException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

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
                PROPS);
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
