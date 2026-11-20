package dev.pointsman.gateway.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Servlet filter that attaches a correlation ID to every incoming request.
 *
 * <h2>Behaviour</h2>
 * <ol>
 *   <li>Reads the {@value #REQUEST_ID_HEADER} request header.  If present, the
 *       caller-supplied value is used as-is (allows end-to-end tracing from an
 *       upstream API gateway or client).</li>
 *   <li>If the header is absent or blank, a short random ID is generated in the
 *       format {@code req-XXXXXXXX} (8 lower-case hex characters).</li>
 *   <li>The ID is stored in the SLF4J {@link MDC} under the key
 *       {@value #MDC_REQUEST_ID} for the duration of the request.  The
 *       {@code application.yml} log pattern already includes {@code %X{requestId}}
 *       so every log line emitted on the request thread will carry this ID
 *       automatically.</li>
 *   <li>A placeholder is also stored under {@value #MDC_TENANT_ID} so the log
 *       pattern's {@code %X{tenantId}} field is never blank (the Week 7 tenant
 *       filter will overwrite this with the real tenant ID).</li>
 *   <li>The ID is echoed back to the caller via the {@value #REQUEST_ID_HEADER}
 *       response header, making it easy for clients to correlate gateway logs with
 *       their own logs.</li>
 *   <li>The gateway-minted request UUID ({@value #GATEWAY_REQUEST_ID}) is returned in
 *       {@value #GATEWAY_REQUEST_ID_HEADER}; an incoming value of that header is ignored.</li>
 *   <li>MDC is <strong>cleared</strong> in a {@code finally} block so the thread
 *       (whether virtual or platform) is returned to the pool clean.</li>
 * </ol>
 *
 * <h2>Streaming path</h2>
 * <p>For SSE streaming requests the Reactor subscription callbacks run on a
 * different thread after the request thread has finished.  The MDC values set
 * here will already have been cleared by the time those callbacks execute.
 * {@link dev.pointsman.gateway.api.ChatCompletionsController#buildSseEmitter} captures
 * a snapshot of the MDC map before handing off to Reactor and restores it inside
 * each callback — see that method for details.
 *
 * <h2>Order</h2>
 * <p>Registered at {@link Ordered#HIGHEST_PRECEDENCE} so the correlation ID is
 * available to every downstream filter and interceptor (including Spring Security).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestCorrelationFilter extends OncePerRequestFilter {

    /** HTTP header name used to read and echo the correlation ID. */
    public static final String REQUEST_ID_HEADER = "X-Request-ID";

    /** MDC key for the request correlation ID (matches {@code %X{requestId}} in the log pattern). */
    public static final String MDC_REQUEST_ID = "requestId";

    /** What a caller-supplied correlation id may look like (8.15): the shape every tracing system
     *  emits, long enough for a UUID with a prefix, and nothing that can shape a log line. */
    static final java.util.regex.Pattern ACCEPTED_ID = java.util.regex.Pattern.compile("[A-Za-z0-9._-]{1,128}");

    /** MDC key for the tenant ID (matches {@code %X{tenantId}} in the log pattern). */
    public static final String MDC_TENANT_ID = "tenantId";

    /** Request attribute: receipt time (epoch ms) — read by the success path AND the exception
     *  handler so the ledger's latency_ms is one uniform measure (receipt → response committed). */
    public static final String REQUEST_START_MS = "pointsman.requestStartMs";

    /** Request attribute (fast-refusal v6, 12 Nov 2026): the monotonic clock ({@link System#nanoTime}) at the same
     *  moment as {@link #REQUEST_START_MS}. This filter runs first ({@link Ordered#HIGHEST_PRECEDENCE}), so it is the
     *  earliest point the gateway controls; a deadline that bounds a refusal is counted from it. */
    public static final String REQUEST_START_NANOS = "pointsman.requestStartNanos";

    /** The current request's {@link #REQUEST_START_NANOS}; {@code fallback} off a servlet request thread or when the
     *  filter did not run (unit callers). */
    public static long ingressNanos(long fallback) {
        var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet
                && servlet.getRequest().getAttribute(REQUEST_START_NANOS) instanceof Long start) {
            return start;
        }
        return fallback;
    }

    /** Request attribute: the GATEWAY-minted client request identity (a {@link UUID}), one per request.
     *  It is the key that joins a usage row to its provider dispatches (V52), so it is never the
     *  caller's correlation id: a caller may reuse {@value #REQUEST_ID_HEADER}, and a caller-controlled
     *  value must not decide which rows share an identity. */
    public static final String GATEWAY_REQUEST_ID = "pointsman.gatewayRequestId";

    /** Response header carrying {@link #GATEWAY_REQUEST_ID} (identity contract of 28 Sep 2026): the SAME UUID the
     *  ledger row, its provider dispatches and its reservation rows are keyed by, so a caller's per-attempt record
     *  joins to them even when the request wrote no ledger row (a refusal). Set here, before every downstream filter,
     *  so intake, auth and journal refusals and SSE responses carry it. Response-only: an incoming header of this
     *  name is never read, so a caller cannot choose which rows share an identity. {@value #REQUEST_ID_HEADER}
     *  keeps its own behaviour. A client that disconnects before the response headers has no value to record. */
    public static final String GATEWAY_REQUEST_ID_HEADER = "X-Pointsman-Request-ID";

    /** Request attribute: the caller's {@value #REQUEST_ID_HEADER}, only when the caller supplied one
     *  that passed {@link #ACCEPTED_ID}; absent when the gateway generated the correlation id. Stored on
     *  the usage row for reference only. */
    public static final String CLIENT_REQUEST_ID = "pointsman.clientRequestId";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {

        request.setAttribute(REQUEST_START_MS, System.currentTimeMillis());
        request.setAttribute(REQUEST_START_NANOS, System.nanoTime());   // fast-refusal v6: the deadline clock
        String requestId = request.getHeader(REQUEST_ID_HEADER);
        // Review finding 8.15: the caller's id lands on every log line and the response, so it is
        // bounded - 128 characters of [A-Za-z0-9._-] - and REGENERATED otherwise, never refused:
        // nothing downstream parses the value (the span tag and the OTLP log attribute carry
        // whatever MDC holds), the caller receives the id actually used, and a malformed
        // correlation id is not worth failing a request over. CR/LF were already unreachable
        // (Tomcat refuses them); this closes length and character class.
        if (requestId == null || !ACCEPTED_ID.matcher(requestId).matches()) {
            requestId = generateRequestId();
        } else {
            request.setAttribute(CLIENT_REQUEST_ID, requestId);
        }
        UUID gatewayRequestId = UUID.randomUUID();
        request.setAttribute(GATEWAY_REQUEST_ID, gatewayRequestId);

        MDC.put(MDC_REQUEST_ID, requestId);
        MDC.put(MDC_TENANT_ID, "");   // Week 7: tenant filter overwrites this with the real tenant ID

        response.setHeader(REQUEST_ID_HEADER, requestId);
        response.setHeader(GATEWAY_REQUEST_ID_HEADER, gatewayRequestId.toString());

        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.clear();
        }
    }

    /**
     * Generates a short, human-readable correlation ID: {@code req-} followed by
     * 8 lower-case hex characters drawn from a random UUID.
     *
     * <p>Example: {@code req-3f7a9c12}
     */
    static String generateRequestId() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        return "req-" + hex.substring(0, 8);
    }
}
