package io.illg.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.config.ProviderProperties;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for provider selection and fallback chain logic in {@link ModelRouter}.
 *
 * <p>All three providers are mocked so tests run without network or Spring context.
 *
 * <p>LENIENT strictness is used because {@code supports()} is stubbed for all providers in
 * {@code @BeforeEach}, but Java's {@code Stream.filter().findFirst()} short-circuits —
 * not every provider's {@code supports()} is called for every test.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ModelRouterTest {

    @Mock LlmProvider openAiProvider;
    @Mock LlmProvider anthropicProvider;
    @Mock LlmProvider ollamaProvider;

    ModelRouter router;

    private static final ProviderProperties PROPS = new ProviderProperties(
            "gpt-4o-mini", "claude-3-haiku-20240307", "llama3.2");

    /**
     * No-wait retry so fallback tests run fast.
     * maxAttempts=1 means each provider is tried once before failing over.
     */
    private static final RetryRegistry NO_WAIT_RETRY =
            RetryRegistry.of(RetryConfig.custom().maxAttempts(1).build());

    @BeforeEach
    void setUp() {
        when(openAiProvider.name()).thenReturn("openai");
        when(anthropicProvider.name()).thenReturn("anthropic");
        when(ollamaProvider.name()).thenReturn("ollama");

        // Realistic prefix-based supports() for each mock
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
                CircuitBreakerRegistry.ofDefaults(),
                NO_WAIT_RETRY,
                PROPS);
    }

    // ── Provider selection ─────────────────────────────────────────────────────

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
        var req  = request("claude-3-haiku-20240307");
        var resp = dummyResponse("claude-3-haiku-20240307");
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
     * An unknown model defaults to the first registered provider (OpenAI).
     * Because OpenAI doesn't {@code supports("unknown-model-xyz")}, the router
     * substitutes the configured fallback model ("gpt-4o-mini").
     */
    @Test
    void unknownModelDefaultsToOpenAiWithFallbackModel() {
        // The substituted request that actually reaches the provider
        var effectiveReq = request(PROPS.openaiFallbackModel());  // "gpt-4o-mini"
        var resp         = dummyResponse(PROPS.openaiFallbackModel());
        when(openAiProvider.complete(effectiveReq)).thenReturn(resp);

        var result = router.complete(request("unknown-model-xyz"));
        assertThat(result).isSameAs(resp);
    }

    // ── Fallback chain ─────────────────────────────────────────────────────────

    @Test
    void fallsBackToAnthropicWhenOpenAiFails() {
        var req         = request("gpt-4o-mini");
        var fallbackReq = request(PROPS.anthropicFallbackModel());  // "claude-3-haiku-20240307"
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

    // ── selectPrimary (package-private, tested directly) ──────────────────────

    @Test
    void selectPrimaryPicksCorrectProvider() {
        assertThat(router.selectPrimary("gpt-4o-mini").name()).isEqualTo("openai");
        assertThat(router.selectPrimary("claude-3-opus-20240229").name()).isEqualTo("anthropic");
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
