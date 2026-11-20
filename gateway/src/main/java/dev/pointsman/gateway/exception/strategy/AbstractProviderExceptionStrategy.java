package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.HttpStatusCodeException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Abstract base that implements the full generic exception-mapping pipeline using the
 * <b>Template Method</b> pattern.
 *
 * <h2>Pipeline (in priority order)</h2>
 * <ol>
 *   <li>Already a {@link GatewayException} → pass through unchanged.</li>
 *   <li>Network / connection error → {@link ProviderUnavailableException}.</li>
 *   <li>Timeout → {@link ProviderTimeoutException}.</li>
 *   <li><b>Provider-specific hook</b> ({@link #mapProviderSpecific}) — subclasses override
 *       this step to handle vendor-specific error bodies/codes before generic logic runs.</li>
 *   <li>HTTP status from Spring's {@link HttpStatusCodeException} in the cause chain.</li>
 *   <li>HTTP status parsed from the exception message string.</li>
 *   <li>Keyword matching across the full cause-chain message.</li>
 *   <li>Catch-all → {@link BadGatewayException}.</li>
 * </ol>
 *
 * <h2>Extending</h2>
 * <p>Subclasses should <em>only</em> override {@link #mapProviderSpecific}.
 * They should <em>not</em> override {@link #map} — doing so would bypass the shared
 * safety steps (connection/timeout detection, cause-chain traversal).
 */
public abstract class AbstractProviderExceptionStrategy implements ProviderExceptionStrategy {

    private static final Logger log = LoggerFactory.getLogger(AbstractProviderExceptionStrategy.class);

    /** Matches any 4xx/5xx status code appearing as a standalone token in a string. */
    private static final Pattern HTTP_STATUS_PATTERN = Pattern.compile("\\b([45]\\d{2})\\b");

    /**
     * Matches the <em>exact</em> message format produced by Spring AI 1.1.x when a
     * provider returns a 4xx/5xx response.
     *
     * <h3>Confirmed format (Spring AI 1.1.x)</h3>
     * <p>{@code RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER} builds the message as:
     * <pre>
     *   String.format("%s - %s", response.getStatusCode().value(), error)
     * </pre>
     * which produces, for example:
     * <pre>
     *   "404 - {\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",...}}"
     *   "429 - {\"error\":{\"message\":\"rate_limit_exceeded\"}}"
     *   "503 - Service Unavailable"
     *   "401 - Incorrect API key provided"
     * </pre>
     * The body after " - " may be raw JSON (starts with '{') or a plain-text string.
     * Group 1 captures the JSON body (only matches when body starts with '{').
     *
     * <h3>⚠  Fragility warning</h3>
     * <p>This message format is an <em>internal implementation detail</em> of
     * {@code RetryUtils} — it is not part of Spring AI's public API contract and
     * is not documented in the reference docs.
     *
     * <ul>
     *   <li>GitHub issue <b>#3857</b> ("Enhance AI Error Classification with
     *       Message Content Analysis") proposes adding body-inspection logic to
     *       {@code RetryUtils} which could change the message format or introduce
     *       new fields in a patch release.</li>
     *   <li>Neither {@code NonTransientAiException} nor {@code TransientAiException}
     *       exposes {@code getStatusCode()} or {@code getResponseBody()} methods —
     *       the only programmatic access to the HTTP status and body is through
     *       the message string.</li>
     * </ul>
     *
     * <h3>Upgrade path for v0.2</h3>
     * <p>Replace this string-parsing approach with a
     * {@code ClientHttpRequestInterceptor} registered on the {@code RestClient.Builder}
     * used by {@code OpenAiApi} / {@code AnthropicApi}.  The interceptor captures the
     * raw {@code ClientHttpResponse} (status code + body) <em>before</em>
     * {@code RetryUtils} fires and stores it in a {@code ThreadLocal&lt;ProviderErrorContext&gt;}.
     * The exception-mapping pipeline reads from the {@code ThreadLocal} instead of
     * parsing {@code getMessage()}.  This approach is version-independent and unaffected
     * by any future changes to {@code RetryUtils}.
     * (Blocked on Spring AI issue <b>#5757</b>: auto-configure does not yet expose a
     * {@code RestClientBuilderCustomizer} hook; requires manual bean construction.)
     *
     * @see org.springframework.ai.retry.RetryUtils
     * @see org.springframework.ai.retry.NonTransientAiException
     * @see org.springframework.ai.retry.TransientAiException
     */
    private static final Pattern SPRING_AI_BODY_PATTERN =
            Pattern.compile("^[45]\\d{2} - (\\{.*)", Pattern.DOTALL);

    // ── Template Method entry point ────────────────────────────────────────────

    /**
     * Runs the full pipeline. Subclasses should not override this method;
     * override {@link #mapProviderSpecific} instead.
     */
    @Override
    public final GatewayException map(String provider, String model, Throwable raw) {

        // Step 1 — Already typed; nothing to re-wrap
        if (raw instanceof GatewayException ge) {
            return ge;
        }

        // Step 2 — Network / connection failures
        if (isConnectionError(raw)) {
            log.debug("[{}] connection error → ProviderUnavailableException", provider);
            return new ProviderUnavailableException(provider, model, raw);
        }

        // Step 3 — Timeout
        if (isTimeoutError(raw)) {
            log.debug("[{}] timeout error → ProviderTimeoutException", provider);
            return new ProviderTimeoutException(provider, model, raw);
        }

        // Extract the HTTP body once so both provider-specific and generic steps can use it
        String responseBody = extractResponseBody(raw);

        // Step 4 — Provider-specific hook (Template Method)
        GatewayException specific = mapProviderSpecific(provider, model, raw, responseBody);
        if (specific != null) {
            log.debug("[{}] provider-specific mapping → {}", provider, specific.getClass().getSimpleName());
            return specific;
        }

        // Step 5 — HTTP status from the Spring cause chain (most reliable)
        HttpStatusCodeException httpEx = findHttpStatusException(raw);
        if (httpEx != null) {
            int status = httpEx.getStatusCode().value();
            String body = httpEx.getResponseBodyAsString();
            log.debug("[{}] HTTP {} → mapping by status", provider, status);   // never the body (inv. 5)
            return mapByStatus(status, body, httpEx.getResponseHeaders(), provider, model, raw);
        }

        // Step 6 — HTTP status parsed from the message string
        String msg = raw.getMessage() != null ? raw.getMessage() : "";
        int statusFromMsg = parseStatusFromMessage(msg);
        if (statusFromMsg > 0) {
            log.debug("[{}] HTTP {} (from message) → mapping by status", provider, statusFromMsg);
            return mapByStatus(statusFromMsg, msg, null, provider, model, raw);
        }

        // Step 7 — Keyword matching on the full cause-chain text
        return mapByKeywords(fullMessage(raw), provider, model, raw);
    }

    // ── Template Method hook ───────────────────────────────────────────────────

    /**
     * Provider-specific mapping hook — the only method subclasses should override.
     *
     * <p>Called after connection/timeout detection but before generic HTTP-status
     * and keyword logic. Return a {@link GatewayException} to short-circuit the
     * pipeline, or {@code null} to fall through to generic handling.
     *
     * @param provider     provider name
     * @param model        model ID
     * @param raw          original exception
     * @param responseBody HTTP response body string if available, otherwise {@code null}
     * @return a typed exception, or {@code null} to continue the pipeline
     */
    protected GatewayException mapProviderSpecific(
            String provider, String model, Throwable raw, String responseBody) {
        return null;  // default: no provider-specific handling — fall through
    }

    // ── Generic status-code dispatch (shared by all providers) ────────────────

    private GatewayException mapByStatus(
            int status, String body, org.springframework.http.HttpHeaders headers,
            String provider, String model, Throwable raw) {
        return switch (status) {
            case 401, 403 -> upstreamAuthRejected(provider, model, raw, Integer.toString(status));
            case 404      -> new ModelNotFoundException(provider, model, raw);
            case 408, 504 -> new ProviderTimeoutException(provider, model, raw);
            case 422      -> new InvalidRequestException(provider, model, raw);
            // 402 Payment Required IS billing by definition (DeepSeek: "Insufficient Balance").
            case 402      -> providerBillingExhausted(provider, model, raw);
            // A 429 is usually contention - but OpenAI ships EXHAUSTED QUOTA on this status too
            // (code insufficient_quota), and the two need opposite operator stories: a rate
            // limit resolves itself, an empty account does not. Body-sniff before defaulting.
            // A genuine rate limit carries the provider's own wait when it says one (headers
            // survive only through the HttpStatusCodeException path - UpstreamRateLimitCapture
            // is what puts a 429 on that path); absent, the cooldown applies its default.
            case 429      -> looksLikeBillingExhaustion(body)
                    ? providerBillingExhausted(provider, model, raw)
                    : new RateLimitException(provider, model, raw,
                            RetryAfterHint.from(headers, java.time.Instant.now()).orElse(null));
            case 500, 502 -> new BadGatewayException(provider, model, raw);
            case 503, 529 -> new ProviderUnavailableException(provider, model, raw);
            case 400      -> map400ByBody(body, provider, model, raw);
            // Review finding 8.5. Everything not named above used to fall through to the keyword
            // pass, whose terminal fallback was a RETRYABLE BadGatewayException - so 405, 406, 407,
            // 409, 410, 411, 412, 413, 414, 415, 416, 417, 418, 421, 423, 424, 425, 426, 428, 431
            // and 451 all read as a gateway fault: the ladder re-sent the same body to every
            // remaining rung and the error penalty landed on every arm, for the CALLER's mistake.
            // "Unknown status" and "unknown 4xx" are different questions: a 4xx is the caller's
            // error by definition, and a fallback that assumed otherwise was the defect rather than
            // the missing cases. The keyword pass still runs first (a 413 body may say "prompt is
            // too long"; a 409 body may say "rate limit"); only the fallback changes, to the
            // non-retryable InvalidRequestException that ProviderCallOutcome reads as the caller's
            // error. An unknown 5xx (501, 505 to 511) stays a retryable BadGatewayException.
            default       -> status >= 400 && status < 500
                    ? mapByKeywords(body + " " + fullMessage(raw), provider, model, raw,
                            () -> new InvalidRequestException(provider, model, raw))
                    : mapByKeywords(body + " " + fullMessage(raw), provider, model, raw);
        };
    }

    /**
     * HTTP 400 is overloaded — inspect the body to distinguish context-window,
     * content-policy, and generic bad-request errors.
     */
    private GatewayException map400ByBody(
            String body, String provider, String model, Throwable raw) {
        if (body == null) return new InvalidRequestException(provider, model, raw);
        String lower = body.toLowerCase();

        if (lower.contains("context_length_exceeded")
                || lower.contains("prompt is too long")
                || lower.contains("too many tokens")
                || lower.contains("maximum context length")) {
            return new ContextWindowExceededException(provider, model, raw);
        }
        // Anthropic ships billing exhaustion as a 400: "Your credit balance is too low".
        if (looksLikeBillingExhaustion(lower)) {
            return providerBillingExhausted(provider, model, raw);
        }
        if (lower.contains("content_filter")
                || lower.contains("content_policy")
                || lower.contains("safety")
                || lower.contains("harmful")) {
            return new ContentPolicyException(provider, model, raw);
        }
        return new InvalidRequestException(provider, model, raw);
    }

    // ── Keyword fallback ──────────────────────────────────────────────────────

    private GatewayException mapByKeywords(
            String text, String provider, String model, Throwable raw) {
        return mapByKeywords(text, provider, model, raw,
                () -> new BadGatewayException(provider, model, raw));
    }

    /** The keyword pass with an explicit terminal fallback: the retryable BadGatewayException
     *  for text of unknown origin, the caller's InvalidRequestException for a 4xx (8.5). */
    private GatewayException mapByKeywords(
            String text, String provider, String model, Throwable raw,
            java.util.function.Supplier<GatewayException> fallback) {
        if (text == null) return fallback.get();
        String lower = text.toLowerCase();

        // Billing before rate limit: insufficient_quota messages also mention quota/limits.
        if (looksLikeBillingExhaustion(lower)) {
            return providerBillingExhausted(provider, model, raw);
        }
        if (lower.contains("rate limit") || lower.contains("too many requests")
                || lower.contains("ratelimit")) {
            return new RateLimitException(provider, model, raw);
        }
        if (lower.contains("overloaded") || lower.contains("service unavailable")
                || lower.contains("capacity")) {
            return new ProviderUnavailableException(provider, model, raw);
        }
        if (lower.contains("unauthorized") || lower.contains("invalid api key")
                || lower.contains("authentication")) {
            return upstreamAuthRejected(provider, model, raw, "keyword-match");
        }
        if (lower.contains("not found") || lower.contains("model_not_found")
                || lower.contains("not_found_error")) {
            return new ModelNotFoundException(provider, model, raw);
        }
        if (lower.contains("context_length") || lower.contains("too long")
                || lower.contains("prompt is too long")) {
            return new ContextWindowExceededException(provider, model, raw);
        }
        if (lower.contains("content_filter") || lower.contains("content_policy")) {
            return new ContentPolicyException(provider, model, raw);
        }
        if (lower.contains("timeout") || lower.contains("timed out")) {
            return new ProviderTimeoutException(provider, model, raw);
        }

        GatewayException fell = fallback.get();
        log.warn("[{}] no specific mapping found; defaulting to {}. cause={}",
                provider, fell.getClass().getSimpleName(), ProviderErrorSummary.of(raw));   // never the text (inv. 5)
        return fell;
    }

    /**
     * The billing-exhaustion census, deliberately CONSERVATIVE - the three shapes established
     * from vendor documentation (DeepSeek 402 "insufficient balance"; OpenAI 429 code
     * {@code insufficient_quota}; Anthropic 400 "credit balance is too low"). Bare "quota" is
     * NOT matched: it is rate-limit vocabulary at several vendors, and misreading contention as
     * an empty account would fire the operator-action ERROR for a condition that heals itself.
     * A vendor whose billing dialect none of these cover belongs in that vendor's
     * {@link #mapProviderSpecific} hook once its real shape is established - the same
     * no-speculative-vocabulary posture as the closed quirk set, applied at the layer where
     * vendor error dialects already live in code.
     */
    private static boolean looksLikeBillingExhaustion(String lowerText) {
        if (lowerText == null) {
            return false;
        }
        String lower = lowerText.toLowerCase();
        return lower.contains("insufficient balance")
                || lower.contains("insufficient_quota")
                || lower.contains("credit balance is too low")
                || lower.contains("insufficient credits")
                // Kimi: 429 exceeded_current_quota_error = insufficient balance / overdue account
                || lower.contains("exceeded_current_quota")
                // Anthropic: the monthly spend cap answers 429 rate_limit_error with NO
                // retry-after and error_code enforced_spend_limit_reached - an account
                // condition until the first of the month or a higher tier, not contention
                || lower.contains("enforced_spend_limit_reached");
    }

    /**
     * Billing exhaustion is the SECOND condition where the gateway can do nothing and a human
     * must act (the first is a rejected credential, whose treatment this mirrors): the caller
     * sees a sanitized 502 and the fallback chain serves; the operator gets the page-someone
     * line. A rate limit never needs this - it resolves itself; an empty account does not.
     */
    private static GatewayException providerBillingExhausted(
            String provider, String model, Throwable raw) {
        log.error("[{}] provider account balance/quota EXHAUSTED - OPERATOR ACTION REQUIRED: "
                        + "top up or raise the quota for this provider's account; until then its "
                        + "traffic is served by fallbacks (cooldown probes re-check it). "
                        + "Upstream: {}", provider, ProviderErrorSummary.of(raw));
        return new dev.pointsman.gateway.exception.ProviderBillingException(provider, model, raw);
    }

    /**
     * Upstream 401/403: the provider rejected the <em>gateway's</em> credential — an operator-side
     * configuration problem, never the client's. The page-someone line at ERROR names the provider,
     * the upstream status and the {@link ProviderErrorSummary} - never the body: provider 401 bodies
     * embed fragments of the failing operator key (and any body can echo the prompt, invariant 5),
     * so neither this log line nor the client-facing {@link UpstreamAuthException} message carries it.
     */
    private static GatewayException upstreamAuthRejected(
            String provider, String model, Throwable raw, String upstreamStatus) {
        log.error("[{}] provider rejected the gateway's credentials (upstream {}) — OPERATOR ACTION "
                        + "REQUIRED: check this provider's API key/permissions. Upstream: {}",
                provider, upstreamStatus, ProviderErrorSummary.of(raw));
        return new UpstreamAuthException(provider, model, raw);
    }

    // ── Shared utilities (accessible to subclasses) ───────────────────────────

    /**
     * Extracts the HTTP response body from the exception using two strategies,
     * tried in priority order:
     *
     * <ol>
     *   <li><b>Spring {@link HttpStatusCodeException}</b> in the cause chain —
     *       highest fidelity: a structured object with typed status code and body
     *       string.  Present when the caller uses Spring's {@code RestTemplate} or
     *       an {@code HttpStatusCodeException}-producing interceptor.</li>
     *   <li><b>Spring AI message parsing</b> — Spring AI's
     *       {@code NonTransientAiException} / {@code TransientAiException} embed the
     *       HTTP status code and raw response body in {@code getMessage()} as
     *       {@code "NNN - {json_body}"} (confirmed for Spring AI 1.1.x; see
     *       {@link #SPRING_AI_BODY_PATTERN} for the fragility caveat).
     *       Returns the JSON body only when it starts with {@code '{'} — plain-text
     *       bodies (e.g. {@code "Incorrect API key provided"}) are not returned and
     *       the pipeline falls through to status-code parsing in step 6.</li>
     * </ol>
     *
     * <p>Returns {@code null} if neither strategy extracts a body.  The pipeline
     * degrades gracefully: step 6 still extracts the numeric status code from the
     * raw message string, and step 7 does keyword matching on the full cause chain.
     */
    protected final String extractResponseBody(Throwable ex) {
        // Strategy 1 — Spring's HttpStatusCodeException: structured, most reliable
        HttpStatusCodeException httpEx = findHttpStatusException(ex);
        if (httpEx != null) return httpEx.getResponseBodyAsString();

        // Strategy 2 — Spring AI message format: "NNN - {json_body}" (see SPRING_AI_BODY_PATTERN)
        // Walk the full cause chain so wrapped exceptions are also inspected.
        Throwable curr = ex;
        while (curr != null) {
            String body = parseBodyFromSpringAiMessage(curr.getMessage());
            if (body != null) return body;
            curr = curr.getCause();
        }

        return null;
    }

    /**
     * Extracts the JSON body from a Spring AI exception message matching the pattern
     * {@code "NNN - \{json\}"} (see {@link #SPRING_AI_BODY_PATTERN}).
     *
     * <p>Returns {@code null} when:
     * <ul>
     *   <li>{@code msg} is null or does not start with a 4xx/5xx code</li>
     *   <li>the body after {@code " - "} is plain text, not JSON (no leading '{')</li>
     * </ul>
     */
    private static String parseBodyFromSpringAiMessage(String msg) {
        if (msg == null) return null;
        Matcher m = SPRING_AI_BODY_PATTERN.matcher(msg);
        return m.find() ? m.group(1).trim() : null;
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * The mapper's CLASSIFICATION of a connection failure (a 503 label). Typed evidence
     * ({@link ConnectionFailure#nothingWasSent}) or a message that reads like one. The message half is a best-effort
     * label only: it never makes a send NOT_SENT and never triggers the connect-only retry (review, 14 September 2026).
     */
    private static boolean isConnectionError(Throwable ex) {
        if (ConnectionFailure.nothingWasSent(ex)) return true;
        for (Throwable curr = ex; curr != null; curr = curr.getCause()) {
            if (curr instanceof IOException ioe && ioe.getMessage() != null
                    && (ioe.getMessage().contains("Connection refused")
                        || ioe.getMessage().contains("Network is unreachable")
                        || ioe.getMessage().contains("No route to host"))) {
                return true;
            }
            if (curr.getCause() == curr) break;
        }
        return false;
    }

    private static boolean isTimeoutError(Throwable ex) {
        Throwable curr = ex;
        while (curr != null) {
            if (curr instanceof SocketTimeoutException || curr instanceof TimeoutException) return true;
            String msg = curr.getMessage();
            if (msg != null && (msg.toLowerCase().contains("timeout")
                    || msg.toLowerCase().contains("timed out"))) {
                return true;
            }
            curr = curr.getCause();
        }
        return false;
    }

    private static HttpStatusCodeException findHttpStatusException(Throwable ex) {
        Throwable curr = ex;
        while (curr != null) {
            if (curr instanceof HttpStatusCodeException sce) return sce;
            curr = curr.getCause();
        }
        return null;
    }

    private static int parseStatusFromMessage(String msg) {
        Matcher m = HTTP_STATUS_PATTERN.matcher(msg);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    private static String fullMessage(Throwable ex) {
        StringBuilder sb = new StringBuilder();
        Throwable curr = ex;
        while (curr != null) {
            if (curr.getMessage() != null) sb.append(curr.getMessage()).append(" ");
            curr = curr.getCause();
        }
        return sb.toString();
    }

    protected static String abbreviate(String s) {
        if (s == null) return "(null)";
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
