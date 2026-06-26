package io.illg.gateway.api;

import io.illg.gateway.exception.GatewayException;
import io.illg.gateway.exception.KeyRateLimitException;
import io.illg.gateway.tenancy.AdminException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * Translates exceptions into OpenAI-compatible error envelopes so that any
 * OpenAI-compatible client (Python {@code openai} SDK, LangChain, LlamaIndex,
 * custom HTTP clients) can parse errors without modification, regardless of
 * which upstream provider (OpenAI, Anthropic, Ollama) caused the failure.
 *
 * <pre>
 * {
 *   "error": {
 *     "message": "...",
 *     "type":    "rate_limit_error"
 *   }
 * }
 * </pre>
 *
 * <h2>Exception routing</h2>
 * <ol>
 *   <li>{@link GatewayException} subclasses — typed provider errors; HTTP status and
 *       error type come directly from the exception (set by
 *       {@link io.illg.gateway.exception.ProviderExceptionMapper}).</li>
 *   <li>{@link MethodArgumentNotValidException} — validation failures on the request DTO; always 400.</li>
 *   <li>{@link Exception} catch-all — unexpected errors; always 502.</li>
 * </ol>
 */
@RestControllerAdvice
public class GatewayExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayExceptionHandler.class);

    // ── Typed provider exceptions ──────────────────────────────────────────────

    /**
     * Key rate-limit (429) — specific handler so we can attach {@code Retry-After: 60}.
     * Spring prefers the most specific {@code @ExceptionHandler}, so this runs before the
     * generic {@link GatewayException} handler below.
     */
    @ExceptionHandler(KeyRateLimitException.class)
    public ResponseEntity<Map<String, Object>> handleKeyRateLimit(KeyRateLimitException ex) {
        log.warn("Key rate limit exceeded: {}", ex.getMessage());
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "60");
        headers.set("X-RateLimit-Limit", "see key configuration");
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .headers(headers)
                .body(Map.of("error", Map.of("message", ex.getMessage(), "type", ex.getErrorType())));
    }

    /**
     * Handles all {@link GatewayException} subtypes.
     *
     * <p>The HTTP status and OpenAI error-type string are carried on the exception itself,
     * set by {@link io.illg.gateway.exception.ProviderExceptionMapper} at the provider layer.
     * This handler just serialises them — no status-code logic here.
     */
    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<Map<String, Object>> handleGatewayException(GatewayException ex) {
        // Log at WARN for retryable (transient), ERROR for non-retryable (client/auth issues)
        if (ex.isRetryable()) {
            log.warn("Provider error [{}]: {}", ex.getClass().getSimpleName(), ex.getMessage());
        } else {
            log.error("Non-retryable provider error [{}]: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
        return errorResponse(
                HttpStatus.resolve(ex.getHttpStatus()),
                ex.getMessage(),
                ex.getErrorType());
    }

    // ── Control-plane (admin API) errors ───────────────────────────────────────

    /**
     * Expected admin-API failures (unknown tenant/key → 404, duplicate username → 409). The status
     * and type are carried on the exception, so an admin 404 never falls through to the global 502
     * catch-all below. More specific than {@link Exception}, so it wins for {@link AdminException}.
     */
    @ExceptionHandler(AdminException.class)
    public ResponseEntity<Map<String, Object>> handleAdmin(AdminException ex) {
        log.warn("Admin API error [{}]: {}", ex.getStatus().value(), ex.getMessage());
        return errorResponse(ex.getStatus(), ex.getMessage(), ex.getType());
    }

    // ── Request validation ─────────────────────────────────────────────────────

    /** Validation failures on the request DTO — 400 Bad Request. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        String firstMessage = ex.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .findFirst()
                .orElse("invalid request");

        return errorResponse(HttpStatus.BAD_REQUEST, firstMessage, "invalid_request_error");
    }

    // ── HTTP status exceptions (e.g. 404 from controllers) ────────────────────

    /**
     * Handles {@link ResponseStatusException} thrown by controllers (e.g. 404 from
     * {@link ModelsController}). Must be declared before the {@link Exception} catch-all so it
     * isn't swallowed and re-mapped to 502.
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException ex) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        if (status == null) status = HttpStatus.INTERNAL_SERVER_ERROR;
        String type = status.is4xxClientError() ? "invalid_request_error" : "provider_error";
        return errorResponse(status, ex.getReason() != null ? ex.getReason() : ex.getMessage(), type);
    }

    // ── Spring Security exceptions ──────────────────────────────────────────────

    /**
     * Translates {@code @PreAuthorize} denials into 403 so they don't fall into the 502 catch-all.
     * Spring Security's {@code ExceptionTranslationFilter} handles 403 at the servlet-filter level,
     * but when method-security AOP throws {@link AccessDeniedException} from inside a controller
     * method, Spring MVC routes it here first.
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleAccessDenied(AccessDeniedException ex) {
        return errorResponse(HttpStatus.FORBIDDEN, "Access denied", "permission_error");
    }

    // ── Catch-all ──────────────────────────────────────────────────────────────

    /**
     * Catch-all for any exception not already mapped to a {@link GatewayException}.
     *
     * <p>Returns 502 so the caller knows the upstream is at fault, not the gateway itself.
     * In practice this should rarely fire — every provider call is wrapped by
     * {@link io.illg.gateway.exception.ProviderExceptionMapper}.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception ex) {
        log.error("Unexpected gateway exception — provider layer should have mapped this", ex);
        return errorResponse(HttpStatus.BAD_GATEWAY,
                "The upstream provider returned an error: " + ex.getMessage(),
                "provider_error");
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String message, String type) {
        if (status == null) status = HttpStatus.BAD_GATEWAY;
        return ResponseEntity.status(status)
                .body(Map.of("error", Map.of("message", message, "type", type)));
    }
}
