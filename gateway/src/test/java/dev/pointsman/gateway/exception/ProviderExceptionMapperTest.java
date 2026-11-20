package dev.pointsman.gateway.exception;

import dev.pointsman.gateway.exception.strategy.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ProviderExceptionMapper} — verifies that the correct
 * {@link ProviderExceptionStrategy} is selected per provider name and that the
 * {@link GenericExceptionStrategy} fallback is used for unknown providers.
 *
 * <p>Tests use real strategy instances (not mocks) so the full pipeline is exercised.
 */
class ProviderExceptionMapperTest {

    private ProviderExceptionMapper mapper;

    @BeforeEach
    void setUp() {
        // Mirrors the Spring context: three registered @Component strategies
        mapper = new ProviderExceptionMapper(List.of(
                new OpenAiExceptionStrategy(),
                new AnthropicExceptionStrategy(),
                new OllamaExceptionStrategy()
        ));
    }

    // ── Strategy selection ────────────────────────────────────────────────────

    @Test
    void openAiStrategySelectedForOpenAiProvider() {
        // OpenAI-specific: context_length_exceeded in body should produce ContextWindowExceededException
        var ex = HttpClientErrorException.create(
                HttpStatus.BAD_REQUEST, "Bad Request",
                HttpHeaders.EMPTY,
                "context_length_exceeded".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8);

        var result = mapper.map("openai", "gpt-4o-mini", ex);

        assertThat(result).isInstanceOf(ContextWindowExceededException.class);
        assertThat(result.getProvider()).isEqualTo("openai");
    }

    @Test
    void anthropicStrategySelectedForAnthropicProvider() {
        // Anthropic-specific: overloaded_error in body should produce ProviderUnavailableException
        var ex = HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests",
                HttpHeaders.EMPTY,
                "overloaded_error".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8);

        var result = mapper.map("anthropic", "claude-haiku-4-5", ex);

        assertThat(result).isInstanceOf(ProviderUnavailableException.class);
        assertThat(result.getProvider()).isEqualTo("anthropic");
    }

    @Test
    void ollamaStrategySelectedForOllamaProvider() {
        var result = mapper.map("ollama", "llama3.2", new ConnectException("Connection refused"));

        assertThat(result).isInstanceOf(ProviderUnavailableException.class);
        assertThat(result.getProvider()).isEqualTo("ollama");
    }

    @Test
    void unknownProviderFallsBackToGenericStrategy() {
        // No registered strategy for "gemini" → GenericExceptionStrategy handles it
        var result = mapper.map("gemini", "gemini-pro", new RuntimeException("HTTP 429"));

        assertThat(result).isInstanceOf(RateLimitException.class);
        assertThat(result.getProvider()).isEqualTo("gemini");
    }

    // ── Edge cases ────────────────────────────────────────────────────────────

    @Test
    void alreadyTypedExceptionPassesThroughUnchanged() {
        var original = new ContextWindowExceededException("openai", "gpt-4o-mini", null);

        var result = mapper.map("openai", "gpt-4o-mini", original);

        assertThat(result).isSameAs(original);
    }

    @Test
    void resultIsNeverNull() {
        assertThat(mapper.map("openai", "gpt-4o-mini", new RuntimeException("whatever")))
                .isNotNull();
    }

    @Test
    void providerAndModelFieldsArePropagatedToResult() {
        var result = mapper.map("openai", "gpt-4o", new RuntimeException("HTTP 429"));

        assertThat(result.getProvider()).isEqualTo("openai");
        assertThat(result.getModel()).isEqualTo("gpt-4o");
    }

    @Test
    void emptyStrategiesListFallsToGenericFallbackForAllProviders() {
        var emptyMapper = new ProviderExceptionMapper(List.of());

        // GenericExceptionStrategy handles everything
        var result = emptyMapper.map("openai", "gpt-4o-mini", new ConnectException("refused"));

        assertThat(result).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void firstMatchingStrategyWins() {
        // Two strategies supporting the same provider — first one should win
        var alwaysRateLimit = new ProviderExceptionStrategy() {
            @Override public boolean supports(String p) { return "openai".equals(p); }
            @Override public GatewayException map(String p, String m, Throwable r) {
                return new RateLimitException(p, m, r);
            }
        };
        var neverCalled = new ProviderExceptionStrategy() {
            @Override public boolean supports(String p) { return "openai".equals(p); }
            @Override public GatewayException map(String p, String m, Throwable r) {
                return new BadGatewayException(p, m, r);
            }
        };

        var m = new ProviderExceptionMapper(List.of(alwaysRateLimit, neverCalled));
        var result = m.map("openai", "gpt-4o-mini", new RuntimeException("anything"));

        assertThat(result).isInstanceOf(RateLimitException.class);
    }
}
