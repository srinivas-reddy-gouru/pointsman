package dev.pointsman.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.ErrorEnvelope;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The cross-origin gate on mutating CONTROL-PLANE requests (September 2026 review, G11).
 *
 * <h2>Why a token check on session requests was not enough</h2>
 * CSRF protection was applied only to requests carrying a session id, on the premise that a Basic
 * request carries no browser-attached credential. Spring Security's own reference manual says
 * otherwise - applications using basic authentication are vulnerable to CSRF - and the mechanism
 * is specified: once a browser answers a {@code WWW-Authenticate: Basic} challenge it attaches the
 * credential to every later request in that path scope (RFC 7617 section 2.2), with none of the
 * SameSite rules that govern cookies. The chain no longer challenges, so no browser newly acquires
 * one; this filter is the layer that does not depend on that, because suppression cannot help a
 * credential already cached, a {@code user:pass@host} URL, or credentials supplied by script.
 *
 * <h2>The rule, and why "absent" allows</h2>
 * <ol>
 *   <li>{@code Sec-Fetch-Site: cross-site} - refuse. Baseline across browsers since March 2023.</li>
 *   <li>No {@code Sec-Fetch-Site}, but an {@code Origin} that is not this host - refuse. The
 *       fallback for browsers predating Fetch Metadata (Safari before 16.4 sends {@code Origin}
 *       on a cross-origin POST but no {@code Sec-Fetch-*}).</li>
 *   <li>Neither header - ALLOW. A request with neither did not come from a browser, and a
 *       non-browser client cannot be made to forge one: there is no ambient credential to ride.
 *       This is deliberate, it is what keeps curl, CI and the load-test harness working, and it
 *       is the standard rule rather than a concession - the Go standard library's cross-origin
 *       protection, Google's Fetch Metadata guidance and Struts all allow on absence. Reading it
 *       as an oversight is the mistake this paragraph exists to prevent.</li>
 * </ol>
 * {@code same-origin} and {@code same-site} both pass: the dashboard is served from the same
 * origin as the API on purpose (nginx and the Vite dev server both proxy {@code /admin/**} so the
 * SameSite=Strict session cookie works), so legitimate browser traffic is always one of those.
 * Allowing {@code same-site} follows the allow-list MDN and OWASP describe, and it is the stated
 * residual: something on a sibling subdomain of the gateway's registrable domain is not refused
 * by this filter. On a deployment where that matters, the answer is not to tighten this alone -
 * a sibling subdomain can also set cookies for the parent domain - but to stop sharing a
 * registrable domain with anything untrusted.
 *
 * <p>Safe methods are untouched - this refuses mutations, not reads - and so is the data plane
 * ({@code /v1/**}), where a bearer key is not ambient and a cross-origin browser call is an
 * ordinary way to use the gateway.
 */
public class ControlPlaneOriginFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ControlPlaneOriginFilter.class);

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "TRACE", "OPTIONS");

    private final ObjectMapper objectMapper;
    private final Predicate<HttpServletRequest> guarded;

    public ControlPlaneOriginFilter(ObjectMapper objectMapper, Predicate<HttpServletRequest> guarded) {
        this.objectMapper = objectMapper;
        this.guarded = guarded;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (SAFE_METHODS.contains(request.getMethod()) || !guarded.test(request)) {
            chain.doFilter(request, response);
            return;
        }
        String reason = refusalReason(request);
        if (reason == null) {
            chain.doFilter(request, response);
            return;
        }
        log.warn("Refused a cross-origin control-plane mutation: {} {} ({})",
                request.getMethod(), request.getServletPath(), reason);
        // Written DIRECTLY, never via sendError: the servlet ERROR dispatch re-enters the filter
        // chain at /error, which belongs to chain 2, and the anonymous 401 there would overwrite
        // this status. The same hazard, and the same answer, as the access-denied handler.
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ErrorEnvelope.of(
                "Cross-origin control-plane request refused.", "forbidden_error", null, "cross_origin_refused"));
    }

    /** Null when the request may proceed; otherwise why it may not. */
    private static String refusalReason(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        if (site != null) {
            return "cross-site".equals(site) ? "Sec-Fetch-Site: cross-site" : null;
        }
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            return null;   // not a browser (see the class javadoc)
        }
        if ("null".equals(origin)) {
            // An opaque origin, and emphatically NOT the absence of one: a sandboxed iframe, a
            // data: or blob: document, and some cross-origin redirect chains all send the literal
            // string "null" - from a browser, carrying whatever ambient credential it has. It was
            // allowed here until the review pass pointed out it is the one case in this branch
            // that is definitely a browser and definitely not this origin.
            return "Origin: null (an opaque origin is never this host)";
        }
        return sameHost(origin, hostOf(request)) ? null : "Origin " + origin + " is not this host";
    }

    /** {@code X-Forwarded-Host} when a proxy set one, else the {@code Host} header. */
    private static String hostOf(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-Host");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');           // a chain of proxies: the client-facing one
            return (comma < 0 ? forwarded : forwarded.substring(0, comma)).trim();
        }
        return request.getHeader("Host");
    }

    /**
     * Whether the {@code Origin} names the host this request was addressed to.
     *
     * <h2>Hosts must match. Ports match only when both sides state one.</h2>
     * A reverse proxy in front of this gateway commonly rewrites the Host header, and nginx's
     * {@code $host} in particular DROPS the port: the dashboard's own proxy forwards
     * {@code Host: localhost} for a browser that addressed {@code localhost:3001}, so a strict
     * host-and-port comparison refuses the shipped deployment on any browser old enough to reach
     * this fallback. That was found by the review pass, not by a test, because no test exercised
     * this branch at all. The gateway cannot know the port the browser used unless something
     * tells it, so it compares what both sides actually state and treats a port the proxy removed
     * as unknown rather than as 80.
     *
     * <p>When BOTH sides state a port and the ports differ, that is a different origin and it is
     * refused. This branch is therefore stricter than the {@code Sec-Fetch-Site} branch above,
     * which allows {@code same-site} and so tolerates a sibling port. Being stricter where more
     * is known is deliberate; the concession is only the case where a proxy removed the
     * information, and the host itself is compared either way.
     */
    private static boolean sameHost(String origin, String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return false;   // cannot prove it matches, so do not assume it does
        }
        try {
            URI parsed = URI.create(origin);
            String originHost = parsed.getHost();
            if (originHost == null || originHost.isBlank()) {
                return false;                     // not an absolute origin: nothing to compare
            }
            String[] hostAndPort = splitHostPort(hostHeader.trim());
            // URI.getHost() keeps the brackets on an IPv6 literal and a Host header may or may
            // not; compare the address itself
            originHost = unbracket(originHost);
            if (!originHost.equalsIgnoreCase(hostAndPort[0])) {
                return false;                     // the host itself differs: always refused
            }
            if (hostAndPort[1] == null || parsed.getPort() == -1) {
                return true;                      // one side states no port: see the javadoc
            }
            return String.valueOf(parsed.getPort()).equals(hostAndPort[1]);
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static String unbracket(String host) {
        return host.length() > 1 && host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
    }

    /** {@code host:port}, {@code host}, {@code [::1]:port} or {@code [::1]} to host and port. */
    private static String[] splitHostPort(String hostHeader) {
        if (hostHeader.startsWith("[")) {                 // IPv6 literal: the port follows the ]
            int close = hostHeader.indexOf(']');
            if (close < 0) {
                return new String[] { hostHeader, null };
            }
            String host = hostHeader.substring(1, close);
            String rest = hostHeader.substring(close + 1);
            return new String[] { host, rest.startsWith(":") && rest.length() > 1 ? rest.substring(1) : null };
        }
        int colon = hostHeader.lastIndexOf(':');
        return colon < 0
                ? new String[] { hostHeader, null }
                : new String[] { hostHeader.substring(0, colon), hostHeader.substring(colon + 1) };
    }
}
