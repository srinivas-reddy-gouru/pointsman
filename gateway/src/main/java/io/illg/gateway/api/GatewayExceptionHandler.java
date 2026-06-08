package io.illg.gateway.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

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
 *     "type":    "..."
 *   }
 * }
 * </pre>
 */
@RestControllerAdvice
public class GatewayExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayExceptionHandler.class);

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

    /** Catch-all — 502 so the caller knows the upstream LLM is at fault, not the gateway. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception ex) {
        log.error("Unhandled gateway exception", ex);
        return errorResponse(HttpStatus.BAD_GATEWAY,
                "The upstream provider returned an error: " + ex.getMessage(),
                "provider_error");
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String message, String type) {
        return ResponseEntity.status(status)
                .body(Map.of("error", Map.of("message", message, "type", type)));
    }
}
