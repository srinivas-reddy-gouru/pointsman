package io.illg.gateway.exception.strategy;

import io.illg.gateway.exception.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the Anthropic-specific hook in {@link AnthropicExceptionStrategy}
 * and verifies fall-through to the generic pipeline for all other errors.
 *
 * <p>Anthropic-specific patterns under test:
 * <ul>
 *   <li>{@code "overloaded_error"} → {@link ProviderUnavailableException}</li>
 *   <li>{@code "not_found_error"} → {@link ModelNotFoundException}</li>
 *   <li>{@code "prompt is too long"} / {@code "too many tokens"} → {@link ContextWindowExceededException}</li>
 *   <li>{@code "content_policy_violation"} → {@link ContentPolicyException}</li>
 * </ul>
 */
class AnthropicExceptionStrategyTest {

    private final AnthropicExceptionStrategy strategy = new AnthropicExceptionStrategy();

    private static final String PROVIDER = "anthropic";
    private static final String MODEL    = "claude-haiku-4-5";

    // ── supports() ────────────────────────────────────────────────────────────

    @Test
    void supportsAnthropic() {
        assertThat(strategy.supports("anthropic")).isTrue();
    }

    @Test
    void doesNotSupportOtherProviders() {
        assertThat(strategy.supports("openai")).isFalse();
        assertThat(strategy.supports("ollama")).isFalse();
        assertThat(strategy.supports("ANTHROPIC")).isFalse();  // case-sensitive
        assertThat(strategy.supports(null)).isFalse();
    }

    // ── Provider-specific: overloaded_error ───────────────────────────────────

    @Test
    void overloadedErrorIn503BodyMapsToProviderUnavailable() {
        var ex = httpServerError(HttpStatus.SERVICE_UNAVAILABLE,
                "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void overloadedErrorKeywordInBodyMapsToProviderUnavailable() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "overloaded_error: too many requests");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    // ── Provider-specific: not_found_error ────────────────────────────────────

    @Test
    void notFoundErrorInBodyMapsToModelNotFoundException() {
        var ex = httpClientError(HttpStatus.NOT_FOUND,
                "{\"error\":{\"type\":\"not_found_error\",\"message\":\"model not found\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ModelNotFoundException.class);
    }

    @Test
    void notFoundErrorKeywordInBodyMapsToModelNotFoundException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "not_found_error: claude-3-haiku-20240307");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ModelNotFoundException.class);
    }

    // ── Provider-specific: prompt too long ────────────────────────────────────

    @Test
    void promptIsTooLongInBodyMapsToContextWindowExceeded() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "{\"error\":{\"message\":\"prompt is too long: 200000 tokens, max 200000\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    void tooManyTokensInBodyMapsToContextWindowExceeded() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "{\"error\":{\"message\":\"too many tokens in this request\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    // ── Provider-specific: content_policy_violation ───────────────────────────

    @Test
    void contentPolicyViolationInBodyMapsToContentPolicyException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "{\"error\":{\"type\":\"content_policy_violation\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContentPolicyException.class);
    }

    // ── Fall-through to generic pipeline ──────────────────────────────────────

    @Test
    void http429FallsThroughToGenericRateLimitMapping() {
        var ex = httpClientError(HttpStatus.TOO_MANY_REQUESTS, "");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(RateLimitException.class);
    }

    @Test
    void http401FallsThroughToGenericAuthenticationMapping() {
        var ex = httpClientError(HttpStatus.UNAUTHORIZED, "");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(AuthenticationException.class);
    }

    @Test
    void http400WithUnknownBodyFallsThroughToInvalidRequest() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "some other error");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void nullBodyFallsThroughToGenericCatchAll() {
        var ex = new RuntimeException("unknown error");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(BadGatewayException.class);
    }

    @Test
    void alreadyTypedGatewayExceptionPassesThroughUnchanged() {
        var original = new RateLimitException(PROVIDER, MODEL, null);

        assertThat(strategy.map(PROVIDER, MODEL, original)).isSameAs(original);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static HttpClientErrorException httpClientError(HttpStatus status, String body) {
        return HttpClientErrorException.create(
                status, status.getReasonPhrase(),
                HttpHeaders.EMPTY, body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private static HttpServerErrorException httpServerError(HttpStatus status, String body) {
        return HttpServerErrorException.create(
                status, status.getReasonPhrase(),
                HttpHeaders.EMPTY, body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }
}
