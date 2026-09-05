package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the full 8-step pipeline in {@link AbstractProviderExceptionStrategy}
 * via {@link GenericExceptionStrategy}, which has no provider-specific overrides.
 *
 * <p>Pipeline order under test:
 * <ol>
 *   <li>Already-typed {@link GatewayException} passes through unchanged.</li>
 *   <li>Connection errors → {@link ProviderUnavailableException}.</li>
 *   <li>Timeout errors → {@link ProviderTimeoutException}.</li>
 *   <li>Provider-specific hook (returns null for Generic — falls through).</li>
 *   <li>HTTP status from Spring {@code HttpStatusCodeException} cause chain.</li>
 *   <li>HTTP status parsed from exception message string.</li>
 *   <li>Keyword matching across full cause-chain text.</li>
 *   <li>Catch-all → {@link BadGatewayException}.</li>
 * </ol>
 */
class GenericExceptionStrategyTest {

    private final GenericExceptionStrategy strategy = new GenericExceptionStrategy();

    private static final String PROVIDER = "test-provider";
    private static final String MODEL    = "test-model";

    // ── supports() ────────────────────────────────────────────────────────────

    @Test
    void supportsAnyProvider() {
        assertThat(strategy.supports("openai")).isTrue();
        assertThat(strategy.supports("anthropic")).isTrue();
        assertThat(strategy.supports("ollama")).isTrue();
        assertThat(strategy.supports("gemini")).isTrue();
        assertThat(strategy.supports("")).isTrue();
        assertThat(strategy.supports(null)).isTrue();
    }

    // ── Step 1: Already typed GatewayException ─────────────────────────────────

    @Test
    void alreadyTypedGatewayExceptionPassesThroughUnchanged() {
        var original = new RateLimitException(PROVIDER, MODEL, null);

        assertThat(strategy.map(PROVIDER, MODEL, original)).isSameAs(original);
    }

    @Test
    void nonRetryableGatewayExceptionAlsoPassesThroughUnchanged() {
        var original = new ContextWindowExceededException(PROVIDER, MODEL, null);

        assertThat(strategy.map(PROVIDER, MODEL, original)).isSameAs(original);
    }

    // ── Step 2: Connection errors ─────────────────────────────────────────────

    @Test
    void connectExceptionMapsToProviderUnavailable() {
        assertThat(strategy.map(PROVIDER, MODEL, new ConnectException("Connection refused")))
                .isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void connectExceptionInCauseMapsToProviderUnavailable() {
        var wrapped = new RuntimeException("I/O failed", new ConnectException("refused"));

        assertThat(strategy.map(PROVIDER, MODEL, wrapped))
                .isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void unknownHostExceptionMapsToProviderUnavailable() {
        assertThat(strategy.map(PROVIDER, MODEL, new UnknownHostException("api.openai.com")))
                .isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void ioExceptionWithConnectionRefusedTextMapsToProviderUnavailable() {
        var ex = new IOException("Connection refused: api.example.com:443");

        assertThat(strategy.map(PROVIDER, MODEL, ex))
                .isInstanceOf(ProviderUnavailableException.class);
    }

    // ── Step 3: Timeout errors ────────────────────────────────────────────────

    @Test
    void socketTimeoutExceptionMapsToProviderTimeout() {
        assertThat(strategy.map(PROVIDER, MODEL, new SocketTimeoutException("Read timed out")))
                .isInstanceOf(ProviderTimeoutException.class);
    }

    @Test
    void concurrentTimeoutExceptionMapsToProviderTimeout() {
        assertThat(strategy.map(PROVIDER, MODEL, new TimeoutException("Async operation timed out")))
                .isInstanceOf(ProviderTimeoutException.class);
    }

    @Test
    void socketTimeoutInCauseMapsToProviderTimeout() {
        var wrapped = new RuntimeException("HTTP failed", new SocketTimeoutException("timeout"));

        assertThat(strategy.map(PROVIDER, MODEL, wrapped))
                .isInstanceOf(ProviderTimeoutException.class);
    }

    // ── Step 5: HTTP status from Spring exception chain ───────────────────────

    @Test
    void http401MapsToUpstreamAuthException() {
        var ex = httpClientError(HttpStatus.UNAUTHORIZED, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(UpstreamAuthException.class);
    }

    @Test
    void http403MapsToUpstreamAuthException() {
        var ex = httpClientError(HttpStatus.FORBIDDEN, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(UpstreamAuthException.class);
    }

    @Test
    void http404MapsToModelNotFoundException() {
        var ex = httpClientError(HttpStatus.NOT_FOUND, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ModelNotFoundException.class);
    }

    @Test
    void http408MapsToProviderTimeoutException() {
        var ex = httpClientError(HttpStatus.REQUEST_TIMEOUT, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderTimeoutException.class);
    }

    @Test
    void http422MapsToInvalidRequestException() {
        var ex = httpClientError(HttpStatus.UNPROCESSABLE_ENTITY, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void http429MapsToRateLimitException() {
        var ex = httpClientError(HttpStatus.TOO_MANY_REQUESTS, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(RateLimitException.class);
    }

    @Test
    void http500MapsToBadGatewayException() {
        var ex = httpServerError(HttpStatus.INTERNAL_SERVER_ERROR, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(BadGatewayException.class);
    }

    @Test
    void http502MapsToBadGatewayException() {
        var ex = httpServerError(HttpStatus.BAD_GATEWAY, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(BadGatewayException.class);
    }

    @Test
    void http503MapsToProviderUnavailableException() {
        var ex = httpServerError(HttpStatus.SERVICE_UNAVAILABLE, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void http504MapsToProviderTimeoutException() {
        var ex = httpServerError(HttpStatus.GATEWAY_TIMEOUT, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderTimeoutException.class);
    }

    // ── HTTP 400 body inspection ──────────────────────────────────────────────

    @Test
    void http400WithContextLengthBodyMapsToContextWindowExceededException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "{\"error\":{\"code\":\"context_length_exceeded\"}}");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    void http400WithMaxContextLengthBodyMapsToContextWindowExceededException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "maximum context length is 4096 tokens, you requested 10000");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    void http400WithPromptTooLongBodyMapsToContextWindowExceededException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "prompt is too long: 200000 tokens");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    void http400WithTooManyTokensBodyMapsToContextWindowExceededException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "too many tokens in the input");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    void http400WithContentFilterBodyMapsToContentPolicyException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST,
                "{\"error\":{\"code\":\"content_filter\"}}");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContentPolicyException.class);
    }

    @Test
    void http400WithContentPolicyBodyMapsToContentPolicyException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "content_policy violation detected");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContentPolicyException.class);
    }

    @Test
    void http400WithSafetyBodyMapsToContentPolicyException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "safety policy rejected this request");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContentPolicyException.class);
    }

    @Test
    void http400WithHarmfulBodyMapsToContentPolicyException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "request contains harmful content");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContentPolicyException.class);
    }

    @Test
    void http400WithGenericBodyMapsToInvalidRequestException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "invalid parameter value: top_k");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void http400WithEmptyBodyMapsToInvalidRequestException() {
        var ex = httpClientError(HttpStatus.BAD_REQUEST, "");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(InvalidRequestException.class);
    }

    // ── Spring AI message-format body extraction (step 4 path) ───────────────
    //
    // Spring AI 1.1.x builds NonTransientAiException messages in RetryUtils as:
    //   String.format("%s - %s", response.getStatusCode().value(), error)
    // Confirmed format: "NNN - <raw_body>" — numeric code, no reason phrase, no "HTTP" prefix.
    // extractResponseBody() matches this via SPRING_AI_BODY_PATTERN and makes the JSON
    // body available to mapProviderSpecific() and mapByStatus() even when no
    // HttpStatusCodeException is present.

    @Test
    void springAiStyle404MessageMapsToModelNotFoundException() {
        // Exact Spring AI 1.1.x format: "NNN - {json}"
        var ex = new RuntimeException(
                "404 - {\"error\":{\"type\":\"model_not_found\",\"message\":\"bad-model\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ModelNotFoundException.class);
    }

    @Test
    void springAiStyle429MessageMapsToRateLimitException() {
        var ex = new RuntimeException(
                "429 - {\"error\":{\"message\":\"rate_limit_exceeded\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(RateLimitException.class);
    }

    @Test
    void springAiStyle401MessageMapsToUpstreamAuthException() {
        var ex = new RuntimeException(
                "401 - {\"error\":{\"message\":\"Invalid API key\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(UpstreamAuthException.class);
    }

    @Test
    void springAiStyle503MessageMapsToProviderUnavailableException() {
        var ex = new RuntimeException(
                "503 - {\"error\":{\"message\":\"service unavailable\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void springAiStyle400WithContextLengthBodyMapsToContextWindowExceeded() {
        var ex = new RuntimeException(
                "400 - {\"error\":{\"code\":\"context_length_exceeded\"," +
                "\"message\":\"This model's maximum context length is 128000 tokens\"}}");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ContextWindowExceededException.class);
    }

    /**
     * Verifies graceful degradation for messages that do NOT match the Spring AI
     * body-extraction pattern (e.g. plain-text bodies, or a format that a future
     * Spring AI version might use).  The pipeline falls through to step 6 (parse
     * numeric status from the message string via {@code HTTP_STATUS_PATTERN}), which
     * correctly returns the right exception type without needing the JSON body.
     */
    @Test
    void nonStandardMessageFormatDegradesToStatusCodeFallback() {
        // Plain-text body: no '{', so SPRING_AI_BODY_PATTERN returns null → step 6 fires.
        // HTTP_STATUS_PATTERN still finds the numeric 404 token and maps correctly.
        var ex = new RuntimeException("404 - model not found (plain text body)");

        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ModelNotFoundException.class);
    }

    @Test
    void springAiMessageBodyWorksWhenInCauseChain() {
        // The message with body may be on an inner exception, not the top-level one
        var inner = new RuntimeException(
                "429 - {\"error\":{\"message\":\"rate limit\"}}");
        var outer = new RuntimeException("upstream call failed", inner);

        assertThat(strategy.map(PROVIDER, MODEL, outer)).isInstanceOf(RateLimitException.class);
    }

    // ── Step 6: Status parsed from message ────────────────────────────────────

    @Test
    void status429InMessageMapsToRateLimitException() {
        var ex = new RuntimeException("HTTP 429 Too Many Requests");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(RateLimitException.class);
    }

    @Test
    void status503InMessageMapsToProviderUnavailableException() {
        var ex = new RuntimeException("Received HTTP 503 from upstream");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void status401InMessageMapsToUpstreamAuthException() {
        var ex = new RuntimeException("HTTP 401 Unauthorized");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(UpstreamAuthException.class);
    }

    @Test
    void status404InMessageMapsToModelNotFoundException() {
        var ex = new RuntimeException("Server returned HTTP 404 Not Found");
        assertThat(strategy.map(PROVIDER, MODEL, ex)).isInstanceOf(ModelNotFoundException.class);
    }

    // ── Step 7: Keyword matching ──────────────────────────────────────────────

    @Test
    void rateLimitKeywordMapsToRateLimitException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("rate limit exceeded")))
                .isInstanceOf(RateLimitException.class);
    }

    @Test
    void tooManyRequestsKeywordMapsToRateLimitException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("too many requests from your IP")))
                .isInstanceOf(RateLimitException.class);
    }

    @Test
    void rateLimitCamelCaseKeywordMapsToRateLimitException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("RateLimit: 60 req/min exceeded")))
                .isInstanceOf(RateLimitException.class);
    }

    @Test
    void overloadedKeywordMapsToProviderUnavailableException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("Server overloaded, try again")))
                .isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void serviceUnavailableKeywordMapsToProviderUnavailableException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("service unavailable at this time")))
                .isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void capacityKeywordMapsToProviderUnavailableException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("insufficient capacity for your request")))
                .isInstanceOf(ProviderUnavailableException.class);
    }

    @Test
    void unauthorizedKeywordMapsToUpstreamAuthException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("unauthorized: bad credentials")))
                .isInstanceOf(UpstreamAuthException.class);
    }

    @Test
    void invalidApiKeyKeywordMapsToUpstreamAuthException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("invalid api key provided")))
                .isInstanceOf(UpstreamAuthException.class);
    }

    @Test
    void authenticationKeywordMapsToUpstreamAuthException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("authentication failed")))
                .isInstanceOf(UpstreamAuthException.class);
    }

    @Test
    void notFoundKeywordMapsToModelNotFoundException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("model not found")))
                .isInstanceOf(ModelNotFoundException.class);
    }

    @Test
    void notFoundErrorKeywordMapsToModelNotFoundException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("not_found_error: unknown model")))
                .isInstanceOf(ModelNotFoundException.class);
    }

    @Test
    void contextLengthKeywordMapsToContextWindowExceededException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("context_length exceeded")))
                .isInstanceOf(ContextWindowExceededException.class);
    }

    @Test
    void contentFilterKeywordMapsToContentPolicyException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("content_filter triggered")))
                .isInstanceOf(ContentPolicyException.class);
    }

    @Test
    void contentPolicyKeywordMapsToContentPolicyException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("content_policy violation")))
                .isInstanceOf(ContentPolicyException.class);
    }

    @Test
    void timeoutKeywordMapsToProviderTimeoutException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("request timed out after 30s")))
                .isInstanceOf(ProviderTimeoutException.class);
    }

    // ── Step 8: Catch-all ─────────────────────────────────────────────────────

    @Test
    void unknownExceptionMappsToBadGatewayException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("something unrecognisable happened")))
                .isInstanceOf(BadGatewayException.class);
    }

    @Test
    void exceptionWithNullMessageMappsToBadGatewayException() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException((String) null)))
                .isInstanceOf(BadGatewayException.class);
    }

    // ── Result fields ─────────────────────────────────────────────────────────

    @Test
    void providerAndModelArePreservedInMappedResult() {
        var result = strategy.map("my-provider", "my-model", new RuntimeException("HTTP 429"));

        assertThat(result.getProvider()).isEqualTo("my-provider");
        assertThat(result.getModel()).isEqualTo("my-model");
    }

    @Test
    void resultIsNeverNull() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException("whatever"))).isNotNull();
    }

    // -- Review finding 8.5: the terminal fallback for an unmapped 4xx ------------------------

    /**
     * Eleven statuses were mapped and everything else fell through to the keyword pass, whose
     * terminal fallback is a RETRYABLE BadGatewayException. A 4xx is the caller's error by
     * definition, and the taxonomy's caller-error rule (never penalize the arm, never re-send the
     * body down the ladder) only applies if the exception says so. A 413 on a 15 MB image was
     * re-sent to every remaining rung and penalized every arm for the caller's mistake.
     */
    @Test
    void anUnmapped4xxIsTheCallersErrorNotARetryableGatewayFault() {
        for (HttpStatus status : List.of(HttpStatus.CONFLICT, HttpStatus.PAYLOAD_TOO_LARGE,
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, HttpStatus.UNAVAILABLE_FOR_LEGAL_REASONS,
                HttpStatus.METHOD_NOT_ALLOWED, HttpStatus.GONE, HttpStatus.I_AM_A_TEAPOT,
                HttpStatus.PRECONDITION_FAILED)) {
            // (414 is deliberately absent: Spring's reason phrase "URI Too Long" is read by the
            // keyword pass as a context-length signal before any fallback applies - a pre-existing
            // property of scanning the reason phrase, noted in the review report, not widened here.)
            var mapped = strategy.map(PROVIDER, MODEL, httpClientError(status, "{\"error\":\"nope\"}"));
            assertThat(mapped).as("%s", status).isInstanceOf(InvalidRequestException.class);
            assertThat(mapped.isRetryable()).as("%s is not retryable", status).isFalse();
        }
    }

    /** The body still wins when it names a known cause: the keyword pass runs BEFORE the fallback. */
    @Test
    void anUnmapped4xxWhoseBodyNamesAKnownCauseKeepsThatMapping() {
        assertThat(strategy.map(PROVIDER, MODEL,
                httpClientError(HttpStatus.PAYLOAD_TOO_LARGE, "prompt is too long for this model")))
                .isInstanceOf(ContextWindowExceededException.class);
        assertThat(strategy.map(PROVIDER, MODEL,
                httpClientError(HttpStatus.CONFLICT, "rate limit reached, slow down")))
                .isInstanceOf(RateLimitException.class);
    }

    /** An unknown 5xx is still the server's fault: retryable, ladder-advancing, arm-penalizing. */
    @Test
    void anUnmapped5xxStaysARetryableBadGateway() {
        for (HttpStatus status : List.of(HttpStatus.NOT_IMPLEMENTED, HttpStatus.INSUFFICIENT_STORAGE,
                HttpStatus.HTTP_VERSION_NOT_SUPPORTED)) {
            var mapped = strategy.map(PROVIDER, MODEL, httpServerError(status, "{\"error\":\"nope\"}"));
            assertThat(mapped).as("%s", status).isInstanceOf(BadGatewayException.class);
            assertThat(mapped.isRetryable()).as("%s is retryable", status).isTrue();
        }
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

    // -- the provider's ask rides the 429 -------------------------------------------------------

    /** Through the HttpStatusCodeException path (what UpstreamRateLimitCapture produces), the
     *  Retry-After header becomes the exception's wait hint. */
    @Test
    void a429WithRetryAfterCarriesTheProvidersAsk() {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.add("Retry-After", "20");
        HttpClientErrorException limited = HttpClientErrorException.create(
                org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", headers,
                "{\"error\":{\"message\":\"Rate limit reached for gpt-4o-mini\"}}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.charset.StandardCharsets.UTF_8);
        assertThat(strategy.map(PROVIDER, MODEL, limited))
                .isInstanceOfSatisfying(dev.pointsman.gateway.exception.RateLimitException.class,
                        ex -> assertThat(ex.retryAfter()).isEqualTo(java.time.Duration.ofSeconds(20)));
    }

    /** From the message path (no headers survived) the hint is null: the default applies. */
    @Test
    void a429FromTheMessagePathHasNoAsk() {
        RuntimeException fromMessage = new RuntimeException(
                "429 - {\"error\":{\"message\":\"Rate limit reached\"}}");
        assertThat(strategy.map(PROVIDER, MODEL, fromMessage))
                .isInstanceOfSatisfying(dev.pointsman.gateway.exception.RateLimitException.class,
                        ex -> assertThat(ex.retryAfter()).isNull());
    }

    /** Two more 429 bodies that are ACCOUNT conditions, not contention: Kimi's quota type and
     *  Anthropic's monthly spend cap (which sends no retry-after by design). */
    @Test
    void quotaShaped429sAreBillingNotRateLimits() {
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException(
                "429 - {\"error\":{\"type\":\"exceeded_current_quota_error\",\"message\":\"insufficient\"}}")))
                .isInstanceOf(dev.pointsman.gateway.exception.ProviderBillingException.class);
        assertThat(strategy.map(PROVIDER, MODEL, new RuntimeException(
                "429 - {\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"You have reached your API usage limits\",\"details\":{\"error_code\":\"enforced_spend_limit_reached\"}}}")))
                .isInstanceOf(dev.pointsman.gateway.exception.ProviderBillingException.class);
    }
}
