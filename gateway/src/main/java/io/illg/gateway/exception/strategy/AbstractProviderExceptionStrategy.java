package io.illg.gateway.exception.strategy;

import io.illg.gateway.exception.*;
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
            log.debug("[{}] HTTP {} → mapping by status. body={}", provider, status, abbreviate(body));
            return mapByStatus(status, body, provider, model, raw);
        }

        // Step 6 — HTTP status parsed from the message string
        String msg = raw.getMessage() != null ? raw.getMessage() : "";
        int statusFromMsg = parseStatusFromMessage(msg);
        if (statusFromMsg > 0) {
            log.debug("[{}] HTTP {} (from message) → mapping by status", provider, statusFromMsg);
            return mapByStatus(statusFromMsg, msg, provider, model, raw);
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
            int status, String body, String provider, String model, Throwable raw) {
        return switch (status) {
            case 401, 403 -> new AuthenticationException(provider, model, raw);
            case 404      -> new ModelNotFoundException(provider, model, raw);
            case 408, 504 -> new ProviderTimeoutException(provider, model, raw);
            case 422      -> new InvalidRequestException(provider, model, raw);
            case 429      -> new RateLimitException(provider, model, raw);
            case 500, 502 -> new BadGatewayException(provider, model, raw);
            case 503, 529 -> new ProviderUnavailableException(provider, model, raw);
            case 400      -> map400ByBody(body, provider, model, raw);
            default       -> mapByKeywords(body + " " + fullMessage(raw), provider, model, raw);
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
        if (text == null) return new BadGatewayException(provider, model, raw);
        String lower = text.toLowerCase();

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
            return new AuthenticationException(provider, model, raw);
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

        log.warn("[{}] no specific mapping found; defaulting to BadGatewayException. text={}",
                provider, abbreviate(text));
        return new BadGatewayException(provider, model, raw);
    }

    // ── Shared utilities (accessible to subclasses) ───────────────────────────

    /**
     * Extracts the HTTP response body from the Spring cause chain.
     * Returns {@code null} if no {@link HttpStatusCodeException} is present.
     */
    protected final String extractResponseBody(Throwable ex) {
        HttpStatusCodeException httpEx = findHttpStatusException(ex);
        return httpEx != null ? httpEx.getResponseBodyAsString() : null;
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private static boolean isConnectionError(Throwable ex) {
        Throwable curr = ex;
        while (curr != null) {
            if (curr instanceof ConnectException || curr instanceof UnknownHostException) return true;
            if (curr instanceof IOException ioe) {
                String msg = ioe.getMessage();
                if (msg != null && (msg.contains("Connection refused")
                        || msg.contains("Network is unreachable")
                        || msg.contains("No route to host"))) {
                    return true;
                }
            }
            curr = curr.getCause();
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
