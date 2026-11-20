package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.*;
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

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(UpstreamAuthException.class);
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

    // ── Spring AI message-format extraction ───────────────────────────────────
    //
    // Spring AI 1.1.x produces NonTransientAiException with a message built by
    // RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER as:
    //   String.format("%s - %s", response.getStatusCode().value(), error)
    // i.e. exactly "NNN - <body>" — numeric status, space-dash-space, raw body.
    // No reason phrase, no "HTTP" prefix.  See SPRING_AI_BODY_PATTERN for the
    // fragility note and the v0.2 upgrade path.

    @Test
    void springAiNotFoundErrorMessageIsMappedToModelNotFoundException() {
        // Exact Spring AI 1.1.x format: "404 - {json_body}"
        var ex = new RuntimeException(
                "404 - {\"type\":\"error\",\"error\":{" +
                "\"type\":\"not_found_error\",\"message\":\"model: claude-haiku-4-5-6\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ModelNotFoundException.class);
    }

    @Test
    void springAiOverloadedErrorMessageIsMappedToProviderUnavailable() {
        var ex = new RuntimeException(
                "529 - {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"," +
                "\"message\":\"Overloaded\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void springAiPromptTooLongMessageIsMappedToContextWindowExceeded() {
        var ex = new RuntimeException(
                "400 - {\"type\":\"error\",\"error\":{" +
                "\"type\":\"invalid_request_error\",\"message\":\"prompt is too long: 210000 tokens\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    void springAiContentPolicyViolationMessageIsMappedToContentPolicyException() {
        var ex = new RuntimeException(
                "400 - {\"type\":\"error\",\"error\":{" +
                "\"type\":\"content_policy_violation\",\"message\":\"Output blocked\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContentPolicyException.class);
    }

    @Test
    void springAiRateLimitMessageIsMappedToRateLimitException() {
        // 429 with JSON body — no Anthropic-specific keyword, falls through to generic 429 mapping
        var ex = new RuntimeException(
                "429 - {\"error\":{\"message\":\"rate limit exceeded\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(RateLimitException.class);
    }

    @Test
    void springAiMessageBodyWorksWhenWrappedInAnotherException() {
        // The NonTransientAiException may itself be wrapped inside another RuntimeException
        var inner = new RuntimeException(
                "404 - {\"type\":\"error\",\"error\":{\"type\":\"not_found_error\"}}");
        var outer = new RuntimeException("Provider call failed", inner);

        assertThat(strategy.map(PROVIDER, MODEL, outer)).isInstanceOf(ModelNotFoundException.class);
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
