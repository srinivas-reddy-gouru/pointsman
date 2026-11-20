package dev.pointsman.gateway.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.observability.RequestCorrelationFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/**
 * Authenticates data-plane ({@code /v1/**}) requests with an API key. It resolves the identity bundle
 * <b>exactly once</b> via {@link IdentityResolver} and attaches it to the {@code SecurityContext} as
 * {@link ApiKeyAuthentication}, so the rate limiter and controller downstream read limits/scopes off the
 * authentication without re-resolving.
 *
 * <h2>Three-way outcome mapping (availability-critical)</h2>
 * <ul>
 *   <li><b>resolver throws</b> (Postgres/Redis infra down) → <b>503</b>, never 401. A DB outage must not
 *       tell every <em>valid</em> customer their key is invalid — this distinction is the whole point.</li>
 *   <li><b>resolver returns empty</b> (unknown key) → <b>401</b>.</li>
 *   <li><b>resolver returns an inactive bundle</b> (revoked / expired / suspended parent) → <b>401</b>.</li>
 * </ul>
 *
 * <h2>No credential vs bad credential</h2>
 * A <em>present but invalid</em> key is ALWAYS 401 — never silently anonymous. A <em>missing</em> key
 * depends on {@code require-virtual-key}: {@code true} → 401; {@code false} → the shared anonymous
 * standalone identity (the no-auth local/self-host trial keeps working), matching the legacy semantics.
 *
 * <p>Registered unconditionally in {@code SecurityConfig} (the only data-plane auth since the cutover);
 * {@link #shouldNotFilter} restricts it to {@code /v1/**}.
 */
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthFilter.class);
    private static final String BEARER_PREFIX = "Bearer ";

    private final IdentityResolver resolver;

    private final java.time.Clock clock;
    private final ObjectMapper objectMapper;
    private final boolean requireKey;
    private final IdentityBundle anonymousIdentity;   // used only when requireKey == false
    private final dev.pointsman.gateway.observability.GatewayTracing tracing;
    private final KeyFormat keyFormat;                // format refusals happen HERE, before any lookup
    private final LastUsedRecorder lastUsed;          // coarse, accepted-requests-only (V37 semantics)

    /** The no-Clock shape (hand-built in tests); production passes the Clock bean. */
    public ApiKeyAuthFilter(IdentityResolver resolver, ObjectMapper objectMapper,
                            boolean requireKey, IdentityBundle anonymousIdentity,
                            dev.pointsman.gateway.observability.GatewayTracing tracing,
                            KeyFormat keyFormat, LastUsedRecorder lastUsed) {
        this(resolver, objectMapper, requireKey, anonymousIdentity, tracing, keyFormat, lastUsed,
                java.time.Clock.systemUTC());
    }

    public ApiKeyAuthFilter(IdentityResolver resolver, ObjectMapper objectMapper,
                            boolean requireKey, IdentityBundle anonymousIdentity,
                            dev.pointsman.gateway.observability.GatewayTracing tracing,
                            KeyFormat keyFormat, LastUsedRecorder lastUsed, java.time.Clock clock) {
        this.clock = clock;
        this.resolver = resolver;
        this.objectMapper = objectMapper;
        this.requireKey = requireKey;
        this.anonymousIdentity = anonymousIdentity;
        this.tracing = tracing;
        this.keyFormat = keyFormat;
        this.lastUsed = lastUsed;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // The auth SPAN covers only the auth decision (extract → resolve → outcome); the downstream
        // chain runs OUTSIDE it, so cache/route/provider spans are siblings under the server span,
        // never nested inside "auth". Rejections write their error inside the span (the outcome IS
        // the auth work); acceptance continues the chain after the span has closed.
        IdentityBundle identity = tracing.in("identity.auth", span -> {
            String rawKey = extractBearer(request.getHeader(HttpHeaders.AUTHORIZATION));

            // ── No credential ────────────────────────────────────────────────────
            if (rawKey == null) {
                if (requireKey) {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "rejected_missing_key");
                    writeErrorUnchecked(response, HttpStatus.UNAUTHORIZED, "authentication_error",
                            dev.pointsman.gateway.exception.ErrorCodes.INVALID_API_KEY,
                            "Missing API key. Provide a key as 'Authorization: Bearer pointsman_...'.");
                    return null;
                }
                // No-auth mode: keyless traffic runs as the shared anonymous standalone identity.
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "anonymous");
                return anonymousIdentity;
            }

            // ── Present credential — the FORMAT speaks first, before any lookup ──
            // Malformed shapes and corrupted checksums are refused without touching cache or
            // database; a wrong-environment key gets a refusal that SAYS WHY, because the holder
            // of a real key pasted into the wrong configuration deserves the diagnosis.
            switch (keyFormat.parse(rawKey)) {
                case KeyFormat.Malformed m -> {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "rejected_malformed_key");
                    writeErrorUnchecked(response, HttpStatus.UNAUTHORIZED, "authentication_error",
                            dev.pointsman.gateway.exception.ErrorCodes.INVALID_API_KEY, "Invalid API key.");
                    return null;
                }
                case KeyFormat.BadChecksum b -> {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "rejected_bad_checksum");
                    writeErrorUnchecked(response, HttpStatus.UNAUTHORIZED, "authentication_error",
                            dev.pointsman.gateway.exception.ErrorCodes.INVALID_API_KEY, "Invalid API key.");
                    return null;
                }
                case KeyFormat.WrongEnvironment we -> {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "rejected_wrong_environment");
                    writeErrorUnchecked(response, HttpStatus.UNAUTHORIZED, "authentication_error",
                            dev.pointsman.gateway.exception.ErrorCodes.INVALID_API_KEY,
                            "This key is for environment '" + we.keyEnvironment() + "' but this gateway is '"
                                    + keyFormat.environment() + "'.");
                    return null;
                }
                case KeyFormat.Ok ok -> { /* fall through to resolution */ }
            }

            // ── Present credential — resolve ONCE ────────────────────────────────
            Optional<IdentityBundle> resolved;
            try {
                resolved = resolver.resolve(rawKey);
            } catch (RuntimeException infraDown) {
                // Identity store (Postgres/Redis) unavailable → 503, NOT 401. The load-bearing
                // distinction: a DB outage must degrade to "retry later", never "your key is invalid".
                log.warn("Identity resolution failed (infra) — returning 503: {}", infraDown.toString());
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "unavailable");
                writeErrorUnchecked(response, HttpStatus.SERVICE_UNAVAILABLE, "service_unavailable", null,
                        "Authentication is temporarily unavailable. Please retry shortly.");
                return null;
            }

            if (resolved.isEmpty()) {                   // unknown key (present but not found)
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "rejected_invalid_key");
                writeErrorUnchecked(response, HttpStatus.UNAUTHORIZED, "authentication_error",
                        dev.pointsman.gateway.exception.ErrorCodes.INVALID_API_KEY, "Invalid API key.");
                return null;
            }
            IdentityBundle bundle = resolved.get();
            // G09: expiry is judged HERE, on every authentication, against the clock - not read
            // back as a boolean frozen when the bundle was built and cached. Revocation and a
            // suspended parent still arrive through pub/sub invalidation, the instant path for
            // events; the passage of time is not an event, so it is checked instead.
            if (!bundle.usableAt(clock.instant())) {    // revoked / expired / suspended-or-missing parent
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "rejected_inactive_key");
                writeErrorUnchecked(response, HttpStatus.UNAUTHORIZED, "authentication_error",
                        dev.pointsman.gateway.exception.ErrorCodes.INVALID_API_KEY,
                        "Revoked, expired, or suspended API key.");
                return null;
            }
            // V36 rotation warning - the ONE surface that reaches the deployment nobody
            // remembers: whoever runs the client sees this header on every response while the
            // old key still works, with the time remaining so it is actionable. Absent outside
            // a rotation; gone after the window because the key itself is gone (401).
            if (bundle.rotationExpiresAt() != null) {
                long remaining = Math.max(0,
                        java.time.Duration.between(clock.instant(), bundle.rotationExpiresAt()).toSeconds());
                response.setHeader("X-Key-Rotation-Remaining-Seconds", Long.toString(remaining));
                response.setHeader("X-Key-Rotation",
                        "this key has been rotated; it stops working in " + remaining + " seconds - switch to the new key");
            }
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.auth.outcome", "authenticated");
            lastUsed.record(bundle.keyId());   // accepted requests only - a refusal is not a use
            return bundle;
        });

        if (identity != null) {
            authenticateAs(identity, request, response, filterChain);
        }
    }

    /** Attaches the identity to the SecurityContext + the cache namespace to the MDC, then continues. */
    private void authenticateAs(IdentityBundle identity, HttpServletRequest request,
                                HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        MDC.put(RequestCorrelationFilter.MDC_TENANT_ID, namespace(identity));   // cache scope (invariant #2)
        // Request-level enrichment on the SERVER span (the tree's root): the human-friendly
        // correlation id and the tenant scope — the trace and the X-Request-ID logs cross-link.
        tracing.tagCurrent("pointsman.request.id", MDC.get(RequestCorrelationFilter.MDC_REQUEST_ID));
        tracing.tagCurrent("pointsman.tenant", namespace(identity));
        // §10a correlation contract, the outbound half: hand the caller the trace id so a support
        // ticket can quote either id — X-Request-ID (logs) or X-Trace-Id (the trace). Absent when
        // tracing is off (currentTraceId() is null) — the off arm emits no half-truths.
        String traceId = tracing.currentTraceId();
        if (traceId != null) {
            response.setHeader("X-Trace-Id", traceId);
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new ApiKeyAuthentication(identity));
        SecurityContextHolder.setContext(context);
        filterChain.doFilter(request, response);
    }

    /** Cache namespace = org id (C3), falling back to key id, then {@code "_anon"} for anonymous traffic. */
    private static String namespace(IdentityBundle id) {
        if (id != null && id.orgId() != null) {
            return id.orgId().toString();
        }
        if (id != null && id.keyId() != null) {
            return id.keyId().toString();
        }
        return "_anon";
    }

    private static String extractBearer(String header) {
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    private void writeError(HttpServletResponse response, HttpStatus status, String type, String code,
                            String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(),
                dev.pointsman.gateway.api.ErrorEnvelope.of(message, type, null, code));
    }

    /** {@link #writeError} for use inside the auth span's lambda (no checked IOException). */
    private void writeErrorUnchecked(HttpServletResponse response, HttpStatus status, String type,
                                     String code, String message) {
        try {
            writeError(response, status, type, code, message);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
