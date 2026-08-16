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
 * Tests the OpenAI-specific hook in {@link OpenAiExceptionStrategy}
 * and verifies that non-OpenAI errors fall through to the generic pipeline.
 *
 * <p>OpenAI-specific patterns under test:
 * <ul>
 *   <li>{@code "context_length_exceeded"} / {@code "maximum context length"} → {@link ContextWindowExceededException}</li>
 *   <li>{@code "content_filter"} / {@code "content_policy_violation"} → {@link ContentPolicyException}</li>
 * </ul>
 */
class OpenAiExceptionStrategyTest {

    private final OpenAiExceptionStrategy strategy = new OpenAiExceptionStrategy();

    private static final String PROVIDER = "openai";
    private static final String MODEL    = "gpt-4o-mini";

    // ── supports() ────────────────────────────────────────────────────────────

    @Test
    void supportsOpenAi() {
        assertThat(strategy.supports("openai")).isTrue();
    }

    @Test
    void doesNotSupportOtherProviders() {
        assertThat(strategy.supports("anthropic")).isFalse();
        assertThat(strategy.supports("ollama")).isFalse();
        assertThat(strategy.supports("gemini")).isFalse();
        assertThat(strategy.supports("OPENAI")).isFalse();  // case-sensitive
        assertThat(strategy.supports("")).isFalse();
        assertThat(strategy.supports(null)).isFalse();
    }

    // ── Provider-specific: context_length_exceeded ────────────────────────────

    @Test
    void contextLengthExceededCodeInBodyMapsToContextWindowExceededException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"too long\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    void maximumContextLengthTextInBodyMapsToContextWindowExceededException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "maximum context length is 128000 tokens, however you requested 200000 tokens");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    // ── Provider-specific: content_filter ─────────────────────────────────────

    @Test
    void contentFilterCodeInBodyMapsToContentPolicyException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "{\"error\":{\"code\":\"content_filter\",\"message\":\"flagged\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContentPolicyException.class);
    }

    @Test
    void contentPolicyViolationTextInBodyMapsToContentPolicyException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "content_policy_violation: request rejected by safety system");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContentPolicyException.class);
    }

    // ── Fall-through to generic pipeline ──────────────────────────────────────

    @Test
    void nullBodyFallsThroughToGenericPipeline() {
        // No HttpStatusCodeException in cause → body is null → hook returns null → generic keyword/catch-all
        var ex = new RuntimeException("internal error");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(BadGatewayException.class);
    }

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
    void http500FallsThroughToGenericBadGatewayMapping() {
        var ex = httpServerError(HttpStatus.INTERNAL_SERVER_ERROR, "");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(BadGatewayException.class);
    }

    @Test
    void alreadyTypedGatewayExceptionPassesThroughUnchanged() {
        var original = new RateLimitException(PROVIDER, MODEL, null);

        assertThat(strategy.map(PROVIDER, MODEL, original)).isSameAs(original);
    }

    @Test
    void http400WithUnrelatedBodyFallsThroughToInvalidRequestException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "unsupported parameter: top_k");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(InvalidRequestException.class);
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
