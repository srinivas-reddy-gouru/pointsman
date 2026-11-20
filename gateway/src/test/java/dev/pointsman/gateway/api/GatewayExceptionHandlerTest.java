package dev.pointsman.gateway.api;

import dev.pointsman.gateway.exception.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link GatewayExceptionHandler} — no Spring context needed.
 *
 * <p>Verifies that each exception type is serialised with the correct HTTP status
 * code and OpenAI-compatible error envelope:
 * <pre>
 * {"error": {"message": "...", "type": "..."}}
 * </pre>
 */
class GatewayExceptionHandlerTest {

    // Envelope-mapping unit tests: the ledger hook is exercised by UsageLedgerFailureTest; here
    // the deps are null and every handle* call passes request=null (the hook no-ops, try-guarded).
    private final GatewayExceptionHandler handler = new GatewayExceptionHandler(null, null);

    private static final String PROVIDER = "openai";
    private static final String MODEL    = "gpt-4o-mini";

    // ── GatewayException dispatch: all 9 subtypes ─────────────────────────────

    @Test
    void rateLimitExceptionMapsTo429WithRateLimitErrorType() {
        var response = handler.handleGatewayException(new RateLimitException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.TOO_MANY_REQUESTS);
        assertErrorType(response, "rate_limit_error");
    }

    @Test
    void upstreamAuthExceptionMapsTo502WithProviderErrorType() {
        // Upstream 401 = the OPERATOR'S provider key failed, not the client's virtual key — the
        // envelope must not claim authentication_error (client auth is the auth filter's 401).
        var response = handler.handleGatewayException(new UpstreamAuthException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.BAD_GATEWAY);
        assertErrorType(response, "provider_error");
    }

    @Test
    void modelNotFoundExceptionMapsTo404WithNotFoundErrorType() {
        var response = handler.handleGatewayException(new ModelNotFoundException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.NOT_FOUND);
        assertErrorType(response, "not_found_error");
    }

    @Test
    void contextWindowExceededMapsTo400WithContextWindowExceededType() {
        var response = handler.handleGatewayException(
                new ContextWindowExceededException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.BAD_REQUEST);
        assertErrorType(response, "context_window_exceeded");
    }

    @Test
    void contentPolicyExceptionMapsTo400WithContentPolicyViolationType() {
        var response = handler.handleGatewayException(new ContentPolicyException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.BAD_REQUEST);
        assertErrorType(response, "content_policy_violation");
    }

    @Test
    void providerUnavailableExceptionMapsTo503WithProviderUnavailableType() {
        var response = handler.handleGatewayException(
                new ProviderUnavailableException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.SERVICE_UNAVAILABLE);
        assertErrorType(response, "provider_unavailable");
    }

    @Test
    void badGatewayExceptionMapsTo502WithProviderErrorType() {
        var response = handler.handleGatewayException(new BadGatewayException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.BAD_GATEWAY);
        assertErrorType(response, "provider_error");
    }

    @Test
    void providerTimeoutExceptionMapsTo408WithTimeoutErrorType() {
        var response = handler.handleGatewayException(new ProviderTimeoutException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.REQUEST_TIMEOUT);
        assertErrorType(response, "timeout_error");
    }

    @Test
    void invalidRequestExceptionMapsTo400WithInvalidRequestErrorType() {
        var response = handler.handleGatewayException(new InvalidRequestException(PROVIDER, MODEL, null), null);

        assertStatus(response, HttpStatus.BAD_REQUEST);
        assertErrorType(response, "invalid_request_error");
    }

    // ── Error envelope shape ──────────────────────────────────────────────────

    @Test
    void responseBodyHasTheFullFourFieldOpenAiEnvelope() {
        var response = handler.handleGatewayException(new RateLimitException(PROVIDER, MODEL, null), null);
        var body     = response.getBody();

        assertThat(body).isNotNull().containsKey("error");

        var errorMap = errorMap(response);

        // All four fields are ALWAYS present (param/code as null when inapplicable) — the
        // OpenAI/LiteLLM shape that SDK retry/classification layers key off.
        assertThat(errorMap.keySet()).containsExactlyInAnyOrder("message", "type", "param", "code");
        assertThat(errorMap.get("message")).asString().isNotBlank();
        assertThat(errorMap.get("param")).isNull();                          // present but null
        assertThat(errorMap.get("code")).isEqualTo("rate_limit_exceeded");   // machine-readable
    }

    @Test
    void typedExceptionsCarryTheirRegistryCode() {
        assertThat(errorMap(handler.handleGatewayException(
                new ContextWindowExceededException(PROVIDER, MODEL, null), null)).get("code"))
                .isEqualTo("context_length_exceeded");
        assertThat(errorMap(handler.handleGatewayException(
                new UpstreamAuthException(PROVIDER, MODEL, null), null)).get("code"))
                .isEqualTo("provider_auth_misconfigured");
        assertThat(errorMap(handler.handleGatewayException(
                new ModelNotFoundException(PROVIDER, MODEL, null), null)).get("code"))
                .isEqualTo("model_not_found");
        // No sub-classification → code present but null, never absent.
        var invalid = errorMap(handler.handleGatewayException(
                new InvalidRequestException(PROVIDER, MODEL, null), null));
        assertThat(invalid).containsKey("code");
        assertThat(invalid.get("code")).isNull();
    }

    @Test
    void validationFailurePutsTheOffendingFieldInParam() {
        var binding = new org.springframework.validation.BeanPropertyBindingResult(
                new Object(), "chatCompletionRequest");
        binding.addError(new org.springframework.validation.FieldError(
                "chatCompletionRequest", "messages", "messages must not be empty"));
        var ex = new MethodArgumentNotValidException(
                org.mockito.Mockito.mock(org.springframework.core.MethodParameter.class), binding);

        var response = handler.handleValidation(ex);
        var errorMap = errorMap(response);

        assertStatus(response, HttpStatus.BAD_REQUEST);
        assertThat(errorMap.get("param")).isEqualTo("messages");            // the OpenAI contract
        assertThat(errorMap.get("message")).isEqualTo("messages must not be empty"); // clean, no concat
        assertThat(errorMap.get("type")).isEqualTo("invalid_request_error");
    }

    @Test
    void errorMessageReflectsExceptionMessage() {
        var ex       = new RateLimitException(PROVIDER, MODEL, null);
        var response = handler.handleGatewayException(ex, null);

        assertThat(errorMap(response).get("message")).isEqualTo(ex.getMessage());
    }

    // ── Catch-all handler ─────────────────────────────────────────────────────

    // ── Database unavailability (dependency-outage drill, 2026-09-14) ─────────

    @Test
    void anUnavailableDatabaseIsASanitised503NotAProviderError() {
        var ex = new org.springframework.jdbc.CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                new java.sql.SQLTransientConnectionException("HikariPool-1 - Connection is not available, "
                        + "request timed out after 2000ms (total=4, active=4, idle=0, waiting=5)"));
        var response = handler.handleDatabaseFailure(ex, null);

        assertStatus(response, HttpStatus.SERVICE_UNAVAILABLE);
        assertErrorType(response, "service_unavailable");
        assertThat(errorMap(response).get("code")).isEqualTo(ErrorCodes.DATABASE_UNAVAILABLE);
        assertThat(errorMap(response).get("message").toString())
                .doesNotContainIgnoringCase("hikari")
                .doesNotContainIgnoringCase("jdbc")
                .doesNotContain("active=")
                .doesNotContain("provider");
    }

    @Test
    void aDatabaseDefectIsNotDisguisedAsARetryableOutage() {
        var response = handler.handleDatabaseFailure(new org.springframework.jdbc.BadSqlGrammarException(
                "load rules", "select nope", new java.sql.SQLException("syntax error", "42601")), null);

        assertStatus(response, HttpStatus.BAD_GATEWAY);
        assertThat(errorMap(response).get("message").toString())
                .as("the catch-all never echoes the SQL").doesNotContain("select nope");
    }

    @Test
    void genericExceptionMapsTo502WithProviderErrorType() {
        var response = handler.handleGeneric(new RuntimeException("unexpected failure"), null);

        assertStatus(response, HttpStatus.BAD_GATEWAY);
        assertErrorType(response, "provider_error");
    }

    /** Inverted 2026-09-14 (review): this used to pin that the raw cause text reached the client. */
    @Test
    void genericExceptionMessageNeverExposesCauseText() {
        var response = handler.handleGeneric(
                new RuntimeException("database crashed at db.internal:5432 for user pointsman"), null);

        assertThat(errorMap(response).get("message").toString())
                .doesNotContain("database crashed")
                .doesNotContain("db.internal")
                .doesNotContain("pointsman");
    }

    @Test
    void genericHandlerReturnsBadGatewayForNullMessage() {
        var response = handler.handleGeneric(new RuntimeException((String) null), null);

        assertStatus(response, HttpStatus.BAD_GATEWAY);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static void assertStatus(ResponseEntity<?> response, HttpStatus expected) {
        assertThat(response.getStatusCode()).isEqualTo(expected);
    }

    private static void assertErrorType(ResponseEntity<Map<String, Object>> response, String expectedType) {
        assertThat(errorMap(response).get("type")).isEqualTo(expectedType);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> errorMap(ResponseEntity<Map<String, Object>> response) {
        return (Map<String, Object>) response.getBody().get("error");
    }
}
