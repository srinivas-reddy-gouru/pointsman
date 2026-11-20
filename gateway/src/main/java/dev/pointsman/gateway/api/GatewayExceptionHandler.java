package dev.pointsman.gateway.api;

import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.ratelimit.RateLimitDeniedException;
import dev.pointsman.gateway.tenancy.AdminException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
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
 *     "type":    "rate_limit_error",
 *     "param":   null,
 *     "code":    "rate_limit_exceeded"
 *   }
 * }
 * </pre>
 *
 * <p>All four fields are always present ({@code param}/{@code code} as JSON {@code null} when
 * inapplicable) — see {@link ErrorEnvelope}. {@code code} strings come from the one registry,
 * {@link dev.pointsman.gateway.exception.ErrorCodes}.
 *
 * <h2>Exception routing</h2>
 * <ol>
 *   <li>{@link GatewayException} subclasses — typed provider errors; HTTP status and
 *       error type come directly from the exception (set by
 *       {@link dev.pointsman.gateway.exception.ProviderExceptionMapper}).</li>
 *   <li>{@link RateLimitDeniedException} - 429 with Retry-After and the X-RateLimit-* headers.</li>
 *   <li>{@link AdminException} - control-plane failures; status carried on the exception (404/409).</li>
 *   <li>The caller's mistakes - {@link MethodArgumentNotValidException} and Spring's own binding
 *       failures (missing parameter, type mismatch, unreadable body) as 400; wrong method 405;
 *       wrong media type 415; unknown path 404; {@link AccessDeniedException} 403;
 *       {@link ResponseStatusException} with its own status.</li>
 *   <li>{@link AsyncRequestNotUsableException} - client gone mid-stream; swallowed, no body.</li>
 *   <li>{@link Exception} catch-all — unexpected errors; always 502.</li>
 * </ol>
 * (The list above previously named only the first, the DTO-validation and the last entries; the
 * other handlers had accumulated without it. Corrected 2026-09-03.)
 */
@RestControllerAdvice
public class GatewayExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayExceptionHandler.class);

    /**
     * R-1 (pre-stream typed error became HTTP 500; found 12-13 Nov 2026 on gb2, pre-existing): every error this advice
     * writes declares its JSON media type. Without it Spring negotiates against the request's Accept header, and a
     * streaming client that accepts only {@code text/event-stream} matched no converter for the JSON envelope: the
     * handler's own write failed (HttpMediaTypeNotAcceptableException) and the container answered 500 in place of the
     * typed status - tokenizer_busy 503 and typed 400s were observed so. A preset concrete Content-Type is written as
     * declared, so the client receives the typed status and the same JSON envelope as every other caller.
     */
    static final org.springframework.http.MediaType ERROR_MEDIA_TYPE = org.springframework.http.MediaType.APPLICATION_JSON;
    private static final dev.pointsman.gateway.observability.RateLimitedLog JOURNAL_REFUSAL_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);

    // ObjectProvider: the ledger hook is ADDITIVE — MVC slice tests (and any context without
    // the tenancy layer) must still boot the advice; absent beans mean the hook no-ops.
    private final org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.tenancy.UsageRecorder> usageRecorder;
    private final org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.observability.GatewayTracing> tracing;
    /** Diagnostic only (follow-up 2): stage timing of journal-admission refusals. Optional, so slices boot without it. */
    private dev.pointsman.gateway.observability.JournalRefusalDiagnostics refusalDiagnostics;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRefusalDiagnostics(dev.pointsman.gateway.observability.JournalRefusalDiagnostics refusalDiagnostics) {
        this.refusalDiagnostics = refusalDiagnostics;
    }

    public GatewayExceptionHandler(
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.tenancy.UsageRecorder> usageRecorder,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.observability.GatewayTracing> tracing) {
        this.usageRecorder = usageRecorder;
        this.tracing = tracing;
    }

    /**
     * Phase A: a terminally-failed DATA-PLANE request lands in the usage ledger — ONE row, the
     * FINAL status the client received, the existing error grammar (envelope code → type), the
     * uniform latency from the correlation filter's receipt stamp. Gated on (a) a {@code /v1}
     * request and (b) an established identity — pre-identity failures (401s, bad keys) have no
     * org to attribute to and stay in metrics/logs (the ruled boundary). Same fail-safe as the
     * recorder itself: never affects the response being written.
     */
    /** @return what happened to the row, for the refusal diagnostics only: written, skipped, refused or failed. */
    private String recordFailureToLedger(jakarta.servlet.http.HttpServletRequest request,
                                       int status, String type, String code, String model) {
        try {
            if (request == null || !request.getRequestURI().startsWith("/v1/")) {
                return "skipped";
            }
            if (Boolean.TRUE.equals(request.getAttribute(
                    dev.pointsman.gateway.pipeline.RequestAdmission.SETTLED_ATTRIBUTE))) {
                return "skipped";   // R2: the controller already settled what the provider billed; one row, not two
            }
            if (Boolean.TRUE.equals(request.getAttribute(
                    dev.pointsman.gateway.pipeline.RequestAdmission.CLEAN_JOURNAL_REFUSAL_ATTRIBUTE))) {
                // Follow-up 3: a typed journal-admission refusal with no provider obligation. Its row would be a new
                // journal identity that could be admitted and hold this response until storage recovers; the refusal
                // is proven without it (response id, RELEASED reservations). The response itself is unchanged.
                return "skipped";
            }
            var auth = org.springframework.security.core.context.SecurityContextHolder
                    .getContext().getAuthentication();
            if (!(auth instanceof dev.pointsman.gateway.identity.ApiKeyAuthentication apiKey)) {
                return "skipped";   // the boundary: no identity, no row
            }
            var recorder = usageRecorder.getIfAvailable();
            if (recorder == null) {
                return "skipped";   // slice context without the tenancy layer — the hook is additive
            }
            Object start = request.getAttribute(
                    dev.pointsman.gateway.observability.RequestCorrelationFilter.REQUEST_START_MS);
            Long latency = start instanceof Long s ? System.currentTimeMillis() - s : null;
            var trace = tracing.getIfAvailable();
            // N5: the deployment a send last went to, from the request's capture; null when nothing was dispatched
            Object capture = request.getAttribute(dev.pointsman.gateway.pipeline.RequestAdmission.CAPTURE_ATTRIBUTE);
            String provider = capture instanceof dev.pointsman.gateway.routing.RoutingOutcome.Capture c
                    ? c.servedProvider() : null;
            recorder.recordFailure(apiKey.identity(), model, provider, status,
                    code != null ? code : type, latency, trace == null ? null : trace.currentTraceId(),
                    dev.pointsman.gateway.tenancy.RequestIdentity.of(request));   // V52: the request's identity
            return "written";
        } catch (dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException e) {
            if (!e.admissionRefused()) {
                log.warn("Failure-ledger recording skipped (non-fatal): {}", e.getMessage());
                return "failed";
            }
            // A request the journal refused at admission has its failure row refused for the same reason: one line a
            // minute with the suppressed count, not one per refused request (bounded-journal round).
            String suffix = JOURNAL_REFUSAL_LOG.allow("journal");
            if (suffix != null) log.warn("Failure-ledger recording skipped (non-fatal): {}{}", e.getMessage(), suffix);
            return "refused";
        } catch (Exception e) {
            log.warn("Failure-ledger recording skipped (non-fatal): {}", e.getMessage());
            return "failed";
        }
    }

    // ── Typed provider exceptions ──────────────────────────────────────────────

    /**
     * Rate-limit denial (429) from the new multi-dimension gateway — carries the dimension + scope that
     * fired and a per-dimension jittered {@code Retry-After} (so a synchronized client fleet doesn't retry
     * in lockstep). The remaining-quota headers ride too: {@code X-RateLimit-Remaining-Requests} /
     * {@code -Tokens} from the exception's {@code rpmRemaining()} / {@code tpmRemaining()}, the same
     * tightest-scope remainder a success response carries. (This javadoc used to say those headers
     * were a follow-up pending the acquire scripts returning a remainder; they do, and the headers
     * are emitted below. Corrected 2026-09-03.)
     */
    @ExceptionHandler(RateLimitDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleRateLimitDenied(RateLimitDeniedException ex,
            jakarta.servlet.http.HttpServletRequest request) {
        log.warn("Rate limit denied: dimension={} scope={}", ex.dimension(), ex.scope());
        recordFailureToLedger(request, 429, "rate_limit_error",
                dev.pointsman.gateway.exception.ErrorCodes.RATE_LIMIT_EXCEEDED, null);
        HttpHeaders headers = new HttpHeaders();
        // A throttle's refusal carries its DERIVED wait - the real number, exact, no jitter
        // (derived waits are naturally spread); everything else keeps the jittered default.
        headers.set(HttpHeaders.RETRY_AFTER, ex.retryAfterSeconds() != null
                ? Long.toString(ex.retryAfterSeconds())
                : Integer.toString(jitteredRetryAfter(ex.dimension())));   // bare header
        headers.set("X-RateLimit-Dimension", ex.dimension());
        if (ex.scope() != null) {
            headers.set("X-RateLimit-Scope", ex.scope());
        }
        // Same remaining-quota headers as a success response (tightest-scope remaining; 0 for the metric that fired).
        if (ex.rpmRemaining() >= 0 && ex.rpmRemaining() < Long.MAX_VALUE) {
            headers.set("X-RateLimit-Remaining-Requests", Long.toString(ex.rpmRemaining()));
        }
        if (ex.tpmRemaining() >= 0 && ex.tpmRemaining() < Long.MAX_VALUE) {
            headers.set("X-RateLimit-Remaining-Tokens", Long.toString(ex.tpmRemaining()));
        }
        String msg = "Rate limit exceeded on " + ex.dimension()
                + (ex.scope() != null ? " (" + ex.scope() + " scope)" : "") + ".";
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .headers(headers)
                .contentType(ERROR_MEDIA_TYPE)
                .body(ErrorEnvelope.of(msg, "rate_limit_error", null,
                        dev.pointsman.gateway.exception.ErrorCodes.RATE_LIMIT_EXCEEDED));
    }

    /**
     * A client that aborts an SSE stream mid-response trips a broken-pipe write, surfaced as
     * {@link AsyncRequestNotUsableException}. The client is already gone — there is nothing to write and
     * nothing to fix — so swallow it at DEBUG rather than letting it fall through to the generic 502
     * handler (which then fails <em>again</em> trying to serialise an error body onto the dead
     * {@code text/event-stream}). Returns {@code void} so no body is written to the closed connection.
     */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleClientDisconnect(AsyncRequestNotUsableException ex) {
        log.debug("Client disconnected mid-stream (async request no longer usable): {}", ex.getMessage());
    }

    /** Per-dimension base retry + 0..3s jitter, so a synchronized client fleet doesn't retry in lockstep. */
    private static int jitteredRetryAfter(String dimension) {
        int base = switch (dimension) {
            case "concurrency" -> 1;    // clears as soon as an in-flight request finishes
            case "budget" -> 30;        // spend windows are long → back off harder
            default -> 5;               // rpm / tpm
        };
        return base + java.util.concurrent.ThreadLocalRandom.current().nextInt(0, 4);
    }

    /**
     * Handles all {@link GatewayException} subtypes.
     *
     * <p>The HTTP status and OpenAI error-type string are carried on the exception itself,
     * set by {@link dev.pointsman.gateway.exception.ProviderExceptionMapper} at the provider layer.
     * This handler just serialises them — no status-code logic here.
     */
    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<Map<String, Object>> handleGatewayException(GatewayException ex,
            jakarta.servlet.http.HttpServletRequest request) {
        // Ledger model enrichment rides the same instanceof mechanism as the header enrichment
        // below: exhaustion doesn't set the base model field, but its FIRST attempted model IS
        // the request's primary (the per-attempt story stays in traces).
        String ledgerModel = ex.getModel();
        if (ledgerModel == null
                && ex instanceof dev.pointsman.gateway.exception.AllModelsUnavailableException amu
                && !amu.attemptedModels().isEmpty()) {
            ledgerModel = amu.attemptedModels().get(0);
        }
        long rowStart = System.nanoTime();
        String rowOutcome = recordFailureToLedger(request, ex.getHttpStatus(), ex.getErrorType(), ex.getCode(), ledgerModel);
        if (refusalDiagnostics != null
                && dev.pointsman.gateway.observability.JournalRefusalDiagnostics.isAdmissionRefusal(ex)) {
            refusalDiagnostics.completedSync(request, rowOutcome, System.nanoTime() - rowStart);   // diagnostic only
        }
        // Log at WARN for retryable (transient), ERROR for non-retryable (client/auth issues)
        if (ex instanceof dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException unavailable
                && unavailable.admissionRefused()) {
            // Refused at journal admission (io_saturated, capacity, epoch ring): counted per request by
            // admission_refused{reason}; logged once a minute with the suppressed count, not once per refusal.
            String suffix = JOURNAL_REFUSAL_LOG.allow("refused");
            if (suffix != null) log.error("Non-retryable provider error [{}]: {}{}", ex.getClass().getSimpleName(),
                    ex.logSafeMessage(), suffix);
        } else if (ex.isRetryable()) {
            // inv. 5: the allowlisted summary, never getMessage() - three provider exceptions append the
            // provider's error body to it, and that message is still what the CLIENT receives below.
            log.warn("Provider error [{}]: {}", ex.getClass().getSimpleName(),
                    dev.pointsman.gateway.exception.ProviderErrorSummary.of(ex));
        } else {
            log.error("Non-retryable provider error [{}]: {}", ex.getClass().getSimpleName(),
                    dev.pointsman.gateway.exception.ProviderErrorSummary.of(ex));
        }
        // THE public rendering (batch 55, review 54 F2): the same builder as the in-band SSE event
        HttpStatus status = HttpStatus.resolve(ex.getHttpStatus());
        ResponseEntity<Map<String, Object>> response = ResponseEntity.status(status != null ? status : HttpStatus.BAD_GATEWAY)
                .contentType(ERROR_MEDIA_TYPE)
                .body(PublicError.envelope(ex));
        // Base-type mechanism, header enrichment (V-8 amended): still the ONE handler entry —
        // subtype-specific response headers ride an instanceof, never a second @ExceptionHandler.
        if (ex instanceof dev.pointsman.gateway.exception.NoCapableModelException nc
                && !nc.missingCapabilities().isEmpty()) {
            addErrorDetail(response, "missing_capability", String.join(",", nc.missingCapabilities()));
            return ResponseEntity.status(response.getStatusCode())
                    .headers(h -> {
                        h.addAll(response.getHeaders());
                        h.add("X-Missing-Capability", String.join(",", nc.missingCapabilities()));
                    })
                    .body(response.getBody());
        }
        // Slice ② (REQ-S9-02/03 exhaustion + REQ-S10-01/04): the structured 503 carries
        // Retry-After + X-Attempted-Models and the attempt path in error.details.
        if (ex instanceof dev.pointsman.gateway.exception.AllModelsUnavailableException unavailable) {
            addErrorDetail(response, "attempted_models", unavailable.attemptedModels());
            return ResponseEntity.status(response.getStatusCode())
                    .headers(h -> {
                        h.addAll(response.getHeaders());
                        h.add("Retry-After", Integer.toString(unavailable.retryAfterSeconds()));
                        h.add("X-Attempted-Models", String.join(",", unavailable.attemptedModels()));
                    })
                    .body(response.getBody());
        }
        if (ex instanceof dev.pointsman.gateway.exception.ModelAccessDeniedException denied
                && denied.allowedModels() != null && !denied.allowedModels().isEmpty()) {
            addErrorDetail(response, "allowed_models", denied.allowedModels());
        }
        // REQ-S4-07 (B-7): the 402 carries the cheapest eligible price + the tightest remaining balance,
        // so a caller sees exactly how short the budget fell (both nullable → only present when known).
        if (ex instanceof dev.pointsman.gateway.exception.BudgetExhaustedException budget) {
            if (budget.cheapestPrice() != null) {
                addErrorDetail(response, "cheapest_price", budget.cheapestPrice().toPlainString());
            }
            if (budget.remainingBalance() != null) {
                addErrorDetail(response, "remaining_balance", budget.remainingBalance().toPlainString());
            }
        }
        return response;
    }

    /** REQ-S10-04: the unified error body's coarse {@code details} object — ADDITIVE to the
     *  existing four-field envelope (message/type/param/code stay byte-compatible). */
    @SuppressWarnings("unchecked")
    private static void addErrorDetail(ResponseEntity<Map<String, Object>> response,
                                       String key, Object value) {
        Map<String, Object> body = response.getBody();
        if (body == null || !(body.get("error") instanceof Map<?, ?> error)) {
            return;
        }
        ((Map<String, Object>) error).computeIfAbsent("details",
                k -> new java.util.LinkedHashMap<String, Object>());
        ((Map<String, Object>) ((Map<String, Object>) error).get("details")).put(key, value);
    }

    // ── Control-plane (admin API) errors ───────────────────────────────────────

    /**
     * Expected admin-API failures (unknown tenant/key → 404, duplicate username → 409). The status
     * and type are carried on the exception, so an admin 404 never falls through to the global 502
     * catch-all below. More specific than {@link Exception}, so it wins for {@link AdminException}.
     */
    @ExceptionHandler(org.springframework.dao.OptimisticLockingFailureException.class)
    public ResponseEntity<Map<String, Object>> handleStaleRegistry(org.springframework.dao.OptimisticLockingFailureException ex) {
        return handleAdmin(AdminException.conflict("The configuration changed concurrently. Reload and review your retained draft before retrying."));
    }

    @ExceptionHandler(AdminException.class)
    public ResponseEntity<Map<String, Object>> handleAdmin(AdminException ex) {
        log.warn("Admin API error [{}]: {}", ex.getStatus().value(), ex.getMessage());
        return errorResponse(ex.getStatus(), ex.getMessage(), ex.getType(), null, null);
    }

    // ── Request validation ─────────────────────────────────────────────────────

    /**
     * Validation failures on the request DTO — 400 Bad Request. The offending field rides in
     * {@code param} (the OpenAI contract for validation errors), not concatenated into the message.
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        var firstError = ex.getBindingResult().getFieldErrors().stream().findFirst().orElse(null);
        String message = firstError != null && firstError.getDefaultMessage() != null
                ? firstError.getDefaultMessage() : "invalid request";
        String param   = firstError != null ? firstError.getField() : null;

        return errorResponse(HttpStatus.BAD_REQUEST, message, "invalid_request_error", param, null);
    }

    // ── Spring MVC binding failures: the caller's mistake, never the provider's ──
    //
    // Without these, Spring's own binding exceptions fell through to the 502 catch-all and a
    // client mistake wore a provider failure: GET /admin/observe/requests without its required
    // `org` returned "502 provider_error: The upstream provider returned an error: Required
    // request parameter 'org' ...", observed live 2026-08-31. Same consequence the unknown-path
    // handler exists for - these were being counted into the provider error rate that alerting
    // reads. The class was censused against the running gateway before being closed here: five
    // members (missing parameter, type mismatch, unreadable body, wrong method, wrong media
    // type), each reproduced as a 502 first. MissingRequestHeaderException and
    // HandlerMethodValidationException are deliberately absent - no controller declares a
    // required single header or @Validated parameters, so a handler for them would be
    // speculative vocabulary. GatewayClientErrorMappingTest pins the DISPATCH, not the methods,
    // because the failure mode is precisely "specific handler missing, catch-all wins".

    /** A required query/form parameter is absent - 400, naming the parameter in {@code param}. */
    @ExceptionHandler(org.springframework.web.bind.MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> handleMissingParameter(
            org.springframework.web.bind.MissingServletRequestParameterException ex) {
        return errorResponse(HttpStatus.BAD_REQUEST,
                "Required parameter '" + ex.getParameterName() + "' is missing",
                "invalid_request_error", ex.getParameterName(), null);
    }

    /** A parameter failed to convert (a malformed UUID, a word where a number goes) - 400. */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException ex) {
        String wanted = ex.getRequiredType() != null ? ex.getRequiredType().getSimpleName() : "value";
        return errorResponse(HttpStatus.BAD_REQUEST,
                "Parameter '" + ex.getName() + "' is not a valid " + wanted,
                "invalid_request_error", ex.getName(), null);
    }

    /**
     * The body could not be read as JSON - 400 with a fixed message. Jackson's own text names
     * parser classes and echoes body fragments, which is diagnostic noise at best and a probe's
     * sonar at worst; the caller who sent the body can see the body.
     */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(
            org.springframework.http.converter.HttpMessageNotReadableException ex) {
        return errorResponse(HttpStatus.BAD_REQUEST,
                "Request body is not valid JSON for this endpoint",
                "invalid_request_error", null, null);
    }

    /** Wrong HTTP method for a real path - 405, saying which methods the path does take. */
    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(
            org.springframework.web.HttpRequestMethodNotSupportedException ex) {
        String allowed = ex.getSupportedMethods() != null
                ? String.join(", ", ex.getSupportedMethods()) : "";
        return errorResponse(HttpStatus.METHOD_NOT_ALLOWED,
                "Method " + ex.getMethod() + " is not allowed for this path"
                        + (allowed.isEmpty() ? "" : " (allowed: " + allowed + ")"),
                "invalid_request_error", null, null);
    }

    /** Wrong Content-Type - 415. Every JSON endpoint here wants application/json. */
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMediaTypeNotSupported(
            org.springframework.web.HttpMediaTypeNotSupportedException ex) {
        return errorResponse(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "Content-Type " + (ex.getContentType() != null ? "'" + ex.getContentType() + "' " : "")
                        + "is not supported here - send application/json",
                "invalid_request_error", null, null);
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
        return errorResponse(status, ex.getReason() != null ? ex.getReason() : ex.getMessage(), type, null, null);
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
        return errorResponse(HttpStatus.FORBIDDEN, "Access denied", "permission_error", null, null);
    }

    // ── Catch-all ──────────────────────────────────────────────────────────────

    /**
     * Catch-all for any exception not already mapped to a {@link GatewayException}.
     *
     * <p>Returns 502 so the caller knows the upstream is at fault, not the gateway itself.
     * In practice this should rarely fire — every provider call is wrapped by
     * {@link dev.pointsman.gateway.exception.ProviderExceptionMapper}.
     */
    /**
     * Unknown paths are a plain 404 {@code not_found_error} — NOT the 502 {@code provider_error}
     * catch-all below. This matters beyond cosmetics: route-scanning bots and typo'd URLs were being
     * counted as provider errors, polluting the error-rate signal alerting is built on.
     */
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleUnknownPath(
            org.springframework.web.servlet.resource.NoResourceFoundException ex) {
        log.debug("Unknown path: /{}", ex.getResourcePath());
        return errorResponse(HttpStatus.NOT_FOUND, "Unknown path: /" + ex.getResourcePath(),
                "not_found_error", null, dev.pointsman.gateway.exception.ErrorCodes.NOT_FOUND);
    }

    /**
     * AN UNAVAILABLE DATABASE IS AN OUTAGE, not a provider failure and not a defect: a sanitised,
     * retryable 503 that names no pool, driver or SQL. The dependency-outage drill (2026-09-14)
     * found a Hikari acquisition timeout reaching clients as "502 provider_error: The upstream
     * provider returned an error: Unable to acquire JDBC Connection [HikariPool-1 - ... active=4,
     * idle=0, waiting=5]" - the wrong status, the wrong blame, and internal state in the body.
     *
     * <p>Anything that is NOT unavailability (bad SQL, a constraint, a mapping error) is a defect
     * and keeps the catch-all below: converting every database exception into a retryable 503
     * would hide defects as outages. {@link dev.pointsman.gateway.exception.DatabaseUnavailability}
     * draws that line.
     */
    @ExceptionHandler({org.springframework.dao.DataAccessException.class,
            org.springframework.transaction.CannotCreateTransactionException.class})
    public ResponseEntity<Map<String, Object>> handleDatabaseFailure(Exception ex,
            jakarta.servlet.http.HttpServletRequest request) {
        if (!dev.pointsman.gateway.exception.DatabaseUnavailability.isUnavailable(ex)) {
            return handleGeneric(ex, request);
        }
        log.warn("Database unavailable [{}]: {}", ex.getClass().getSimpleName(), ex.getMessage());
        recordFailureToLedger(request, 503, "service_unavailable",
                dev.pointsman.gateway.exception.ErrorCodes.DATABASE_UNAVAILABLE, null);
        return errorResponse(HttpStatus.SERVICE_UNAVAILABLE,
                "The gateway's database is temporarily unavailable. Please retry shortly.",
                "service_unavailable", null, dev.pointsman.gateway.exception.ErrorCodes.DATABASE_UNAVAILABLE);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneric(Exception ex,
            jakarta.servlet.http.HttpServletRequest request) {
        if (dev.pointsman.gateway.exception.ProviderErrorSummary.carriesProviderError(ex)) {
            // A provider failure in the chain: its message (and every message the stack trace would
            // render) can be the provider's error body - the allowlisted summary only (inv. 5).
            log.error("Unexpected gateway exception — provider layer should have mapped this: {}",
                    dev.pointsman.gateway.exception.ProviderErrorSummary.of(ex));
        } else {
            log.error("Unexpected gateway exception — provider layer should have mapped this", ex);
        }
        recordFailureToLedger(request, 502, "provider_error", null, null);
        return errorResponse(HttpStatus.BAD_GATEWAY,
                // A fixed message: the exception's own text is never sent (and is logged above only when
                // no provider failure is in its chain). It used to
                // be appended here, which put pool state, SQL and hostnames in client responses for any
                // exception no specific handler mapped (review, 2026-09-14). The 502/provider_error
                // status and type are unchanged here; correcting them is a separate contract decision.
                "The gateway could not complete the request.",
                "provider_error", null, null);
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String message, String type, String param, String code) {
        if (status == null) status = HttpStatus.BAD_GATEWAY;
        return ResponseEntity.status(status)
                .contentType(ERROR_MEDIA_TYPE)
                .body(ErrorEnvelope.of(message, type, param, code));
    }
}
