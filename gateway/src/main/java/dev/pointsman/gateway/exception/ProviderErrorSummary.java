package dev.pointsman.gateway.exception;

import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * THE chokepoint between a provider failure and a log line (invariant 5 on the error path).
 *
 * <p>A provider's error body is uncontrolled text: it can echo the caller's prompt, and a 401 body
 * can carry a fragment of the operator's key. Spring AI puts that body verbatim into the exception
 * MESSAGE ({@code "HTTP 500 - <body>"}), the Anthropic stream into {@code "Response exception,
 * Status: [500], Body:[<body>]"}, and three gateway exceptions used to append it to their own
 * message. So no provider exception's message - and no exception whose cause chain holds one - may
 * reach a logger, either as a {@code {}} argument or as the trailing throwable (which renders every
 * message in the chain). Live probe, 9 October 2026: a canary body appeared in four log lines.
 *
 * <p>What a summary keeps is ALLOWLISTED, never filtered: per link of the cause chain, the class's
 * simple name; for a {@link GatewayException} its status, type, code, provider and model (all
 * gateway-authored, closed vocabularies or registry names) and its {@link
 * GatewayException#logSafeMessage() log-safe message}; for any other link a closed category and the
 * upstream HTTP status when one can be read - as DIGITS ONLY, so parsing a message for it can never
 * copy the message. Truncating would not do: a canary can sit in the first bytes.
 * Correlation ids ride the MDC, which every log line already carries.
 *
 * <p>Depth-bounded and self-reference guarded, so a pathological chain cannot produce an unbounded
 * line.
 */
public final class ProviderErrorSummary {

    private static final int MAX_DEPTH = 6;

    /** Spring AI: "HTTP 500 - body" (autoconfigured handler) or "500 - body" (RetryUtils default). */
    private static final Pattern SPRING_AI_STATUS = Pattern.compile("^(?:HTTP )?([1-5]\\d{2}) - ");
    /** Spring AI Anthropic streaming: "Response exception, Status: [500 INTERNAL_SERVER_ERROR], Body:[...]". */
    private static final Pattern BRACKETED_STATUS = Pattern.compile("^Response exception, Status: \\[([1-5]\\d{2})\\b");

    private ProviderErrorSummary() {
    }

    /** The allowlisted one-line description of {@code failure} and its cause chain. Never null. */
    public static String of(Throwable failure) {
        if (failure == null) {
            return "none";
        }
        StringBuilder line = new StringBuilder();
        Throwable t = failure;
        for (int depth = 0; t != null && depth < MAX_DEPTH; depth++) {
            if (depth > 0) {
                line.append(" <- ");
            }
            line.append(t.getClass().getSimpleName());
            if (t instanceof GatewayException ge) {
                line.append("[status=").append(ge.getHttpStatus())
                        .append(" type=").append(ge.getErrorType())
                        .append(" code=").append(ge.getCode())
                        .append(" provider=").append(ge.getProvider())
                        .append(" model=").append(ge.getModel())
                        .append("]: ").append(ge.logSafeMessage());
            } else {
                line.append("[category=").append(category(t));
                int status = statusOf(t);
                if (status > 0) {
                    line.append(" upstream_status=").append(status);
                }
                line.append(']');
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        if (t != null && t.getCause() != t) {
            line.append(" <- ...");
        }
        return line.toString();
    }

    /** The first upstream HTTP status found in the chain, or -1. Digits only, by construction. */
    public static int upstreamStatus(Throwable failure) {
        Throwable t = failure;
        for (int depth = 0; t != null && depth < MAX_DEPTH; depth++) {
            int status = statusOf(t);
            if (status > 0) {
                return status;
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return -1;
    }

    /**
     * Whether the chain carries an exception whose message may hold provider-supplied text. A
     * logger given such a throwable would render that text; log {@link #of} instead. A chain that
     * does not is gateway-internal and keeps its stack trace.
     */
    public static boolean carriesProviderError(Throwable failure) {
        Throwable t = failure;
        for (int depth = 0; t != null && depth < MAX_DEPTH * 2; depth++) {
            if (t instanceof TransientAiException || t instanceof NonTransientAiException
                    || t instanceof RestClientResponseException || t instanceof WebClientResponseException
                    || (t instanceof GatewayException && t.getCause() != null)
                    || BRACKETED_STATUS.matcher(String.valueOf(t.getMessage())).find()) {
                return true;
            }
            for (Throwable suppressed : t.getSuppressed()) {
                if (suppressed != t && carriesProviderError(suppressed)) {
                    return true;
                }
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return false;
    }

    private static String category(Throwable t) {
        if (t instanceof TransientAiException) return "transient";
        if (t instanceof NonTransientAiException) return "non_transient";
        if (t instanceof RestClientResponseException || t instanceof WebClientResponseException) return "http_error";
        if (t instanceof SocketTimeoutException || t instanceof TimeoutException) return "timeout";
        if (t instanceof IOException) return "io";
        if (t instanceof RuntimeException) return "runtime";
        return "other";
    }

    private static int statusOf(Throwable t) {
        if (t instanceof RestClientResponseException r) {
            return r.getStatusCode().value();
        }
        if (t instanceof WebClientResponseException w) {
            return w.getStatusCode().value();
        }
        String message = t.getMessage();
        if (message == null) {
            return -1;
        }
        Matcher m = SPRING_AI_STATUS.matcher(message);
        if (m.find()) {
            return Integer.parseInt(m.group(1));
        }
        m = BRACKETED_STATUS.matcher(message);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }
}
