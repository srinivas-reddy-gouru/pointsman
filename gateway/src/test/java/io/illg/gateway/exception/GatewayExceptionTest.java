package io.illg.gateway.exception;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies all nine {@link GatewayException} subclasses carry the correct
 * HTTP status code, OpenAI-compatible error type string, retryability flag,
 * message content, and cause.
 *
 * <p>These tests guard against accidental changes to the exception contract
 * that would break client error-handling or the router's fallback logic.
 */
class GatewayExceptionTest {

    private static final String   PROVIDER = "openai";
    private static final String   MODEL    = "gpt-4o-mini";
    private static final Throwable CAUSE   = new RuntimeException("upstream error");

    // ── AuthenticationException — 401, not retryable ──────────────────────────

    @Test
    void authenticationException_http401_notRetryable() {
        var ex = new AuthenticationException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getProvider()).isEqualTo(PROVIDER);
        assertThat(ex.getModel()).isEqualTo(MODEL);
        assertThat(ex.getHttpStatus()).isEqualTo(401);
        assertThat(ex.getErrorType()).isEqualTo("authentication_error");
        assertThat(ex.isRetryable()).isFalse();
        assertThat(ex.getCause()).isSameAs(CAUSE);
        assertThat(ex.getMessage()).contains(PROVIDER);
    }

    @Test
    void authenticationException_nullCause_usesDefaultMessage() {
        var ex = new AuthenticationException(PROVIDER, MODEL, null);

        assertThat(ex.getMessage()).contains("invalid or missing API key");
        assertThat(ex.getCause()).isNull();
    }

    // ── RateLimitException — 429, retryable ───────────────────────────────────

    @Test
    void rateLimitException_http429_retryable() {
        var ex = new RateLimitException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getHttpStatus()).isEqualTo(429);
        assertThat(ex.getErrorType()).isEqualTo("rate_limit_error");
        assertThat(ex.isRetryable()).isTrue();
        assertThat(ex.getMessage()).contains(PROVIDER).contains(MODEL);
    }

    // ── ModelNotFoundException — 404, retryable ────────────────────────────────

    @Test
    void modelNotFoundException_http404_retryable() {
        var ex = new ModelNotFoundException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getHttpStatus()).isEqualTo(404);
        assertThat(ex.getErrorType()).isEqualTo("not_found_error");
        assertThat(ex.isRetryable()).isTrue();
        assertThat(ex.getMessage()).contains(MODEL).contains(PROVIDER);
    }

    // ── ContextWindowExceededException — 400, not retryable ───────────────────

    @Test
    void contextWindowExceededException_http400_notRetryable() {
        var ex = new ContextWindowExceededException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getHttpStatus()).isEqualTo(400);
        assertThat(ex.getErrorType()).isEqualTo("context_window_exceeded");
        assertThat(ex.isRetryable()).isFalse();
        assertThat(ex.getMessage()).contains(MODEL).contains(PROVIDER);
    }

    // ── ContentPolicyException — 400, not retryable ───────────────────────────

    @Test
    void contentPolicyException_http400_notRetryable() {
        var ex = new ContentPolicyException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getHttpStatus()).isEqualTo(400);
        assertThat(ex.getErrorType()).isEqualTo("content_policy_violation");
        assertThat(ex.isRetryable()).isFalse();
        assertThat(ex.getMessage()).contains(PROVIDER);
    }

    // ── ProviderUnavailableException — 503, retryable ─────────────────────────

    @Test
    void providerUnavailableException_http503_retryable() {
        var ex = new ProviderUnavailableException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getHttpStatus()).isEqualTo(503);
        assertThat(ex.getErrorType()).isEqualTo("provider_unavailable");
        assertThat(ex.isRetryable()).isTrue();
        assertThat(ex.getMessage()).contains(PROVIDER);
    }

    @Test
    void providerUnavailableException_nullCause_messageHasNoNullLiteral() {
        var ex = new ProviderUnavailableException(PROVIDER, MODEL, null);

        assertThat(ex.getMessage()).doesNotContain("null").contains(PROVIDER);
    }

    // ── BadGatewayException — 502, retryable ──────────────────────────────────

    @Test
    void badGatewayException_http502_retryable() {
        var ex = new BadGatewayException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getHttpStatus()).isEqualTo(502);
        assertThat(ex.getErrorType()).isEqualTo("provider_error");
        assertThat(ex.isRetryable()).isTrue();
        assertThat(ex.getMessage()).contains(PROVIDER);
    }

    @Test
    void badGatewayException_nullCause_doesNotThrow() {
        var ex = new BadGatewayException(PROVIDER, MODEL, null);

        assertThat(ex.getCause()).isNull();
        assertThat(ex.getMessage()).contains(PROVIDER);
    }

    // ── ProviderTimeoutException — 408, retryable ─────────────────────────────

    @Test
    void providerTimeoutException_http408_retryable() {
        var ex = new ProviderTimeoutException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getHttpStatus()).isEqualTo(408);
        assertThat(ex.getErrorType()).isEqualTo("timeout_error");
        assertThat(ex.isRetryable()).isTrue();
        assertThat(ex.getMessage()).contains(PROVIDER).contains(MODEL);
    }

    // ── InvalidRequestException — 400, not retryable ─────────────────────────

    @Test
    void invalidRequestException_http400_notRetryable() {
        var ex = new InvalidRequestException(PROVIDER, MODEL, CAUSE);

        assertThat(ex.getHttpStatus()).isEqualTo(400);
        assertThat(ex.getErrorType()).isEqualTo("invalid_request_error");
        assertThat(ex.isRetryable()).isFalse();
        assertThat(ex.getMessage()).contains(PROVIDER);
    }

    @Test
    void invalidRequestException_nullCause_doesNotThrow() {
        var ex = new InvalidRequestException(PROVIDER, MODEL, null);

        assertThat(ex.getCause()).isNull();
        assertThat(ex.getMessage()).contains(PROVIDER);
    }

    // ── toString ──────────────────────────────────────────────────────────────

    @Test
    void toStringContainsClassNameProviderModelAndStatus() {
        var ex  = new RateLimitException(PROVIDER, MODEL, null);
        var str = ex.toString();

        assertThat(str).contains("RateLimitException")
                       .contains(PROVIDER)
                       .contains(MODEL)
                       .contains("429");
    }

    // ── Retryability matrix ────────────────────────────────────────────────────

    @Test
    void retryabilityIsCorrectForAllSubclasses() {
        // Retryable
        assertThat(new RateLimitException(PROVIDER, MODEL, null).isRetryable()).isTrue();
        assertThat(new ModelNotFoundException(PROVIDER, MODEL, null).isRetryable()).isTrue();
        assertThat(new ProviderUnavailableException(PROVIDER, MODEL, null).isRetryable()).isTrue();
        assertThat(new BadGatewayException(PROVIDER, MODEL, null).isRetryable()).isTrue();
        assertThat(new ProviderTimeoutException(PROVIDER, MODEL, null).isRetryable()).isTrue();

        // Non-retryable
        assertThat(new AuthenticationException(PROVIDER, MODEL, null).isRetryable()).isFalse();
        assertThat(new ContextWindowExceededException(PROVIDER, MODEL, null).isRetryable()).isFalse();
        assertThat(new ContentPolicyException(PROVIDER, MODEL, null).isRetryable()).isFalse();
        assertThat(new InvalidRequestException(PROVIDER, MODEL, null).isRetryable()).isFalse();
    }
}
