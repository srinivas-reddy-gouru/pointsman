package io.illg.gateway.tenancy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.observability.RequestCorrelationFilter;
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
 * Authenticates data-plane ({@code /v1/**}) requests with a virtual key.
 *
 * <p>Reads {@code Authorization: Bearer sk-illg-…}, resolves it via {@link VirtualKeyAuthenticator},
 * and on success places a {@link VirtualKeyAuthentication} in the {@code SecurityContext} and the
 * tenant id in the MDC (so logs and the cache namespace are tenant-scoped). On failure it writes the
 * gateway's OpenAI-compatible 401 envelope and stops the chain.
 *
 * <h2>Enforcement modes</h2>
 * <ul>
 *   <li>A <b>present but invalid</b> key (unknown / revoked / expired) is always rejected with 401 —
 *       presenting a bad credential is an error regardless of configuration.</li>
 *   <li>A <b>missing</b> key depends on {@code illg.auth.require-virtual-key}: when {@code true}
 *       (production default) the request is rejected 401; when {@code false} (the test profile, and
 *       opt-in open deployments) the request proceeds anonymously and the controller falls back to the
 *       {@code _anon} tenant — preserving the pre-auth behaviour.</li>
 * </ul>
 *
 * <p>Registered inside the Spring Security chain (see {@code SecurityConfig}) rather than as a
 * servlet {@code @Component}, so the {@code SecurityContext} it sets survives to the controller and it
 * is not double-registered. {@link #shouldNotFilter} restricts it to {@code /v1/**}, leaving the
 * control plane to HTTP Basic.
 */
public class VirtualKeyAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(VirtualKeyAuthFilter.class);

    private static final String BEARER_PREFIX = "Bearer ";

    private final VirtualKeyAuthenticator authenticator;
    private final ObjectMapper objectMapper;
    private final boolean requireKey;
    private final VirtualKeyPrincipal defaultPrincipal;

    public VirtualKeyAuthFilter(VirtualKeyAuthenticator authenticator, ObjectMapper objectMapper,
                                boolean requireKey, VirtualKeyPrincipal defaultPrincipal) {
        this.authenticator = authenticator;
        this.objectMapper = objectMapper;
        this.requireKey = requireKey;
        this.defaultPrincipal = defaultPrincipal;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        String rawKey = extractBearer(request.getHeader(HttpHeaders.AUTHORIZATION));

        if (rawKey == null) {
            if (requireKey) {
                writeUnauthorized(response, "Missing API key. Provide a virtual key as "
                        + "'Authorization: Bearer sk-illg-...'.");
                return;
            }
            // No-auth mode: every keyless request acts as the shared default key (anonymous consumer),
            // so budgets, rate limits, and usage recording all apply through the same path.
            authenticateAs(defaultPrincipal, request, response, filterChain);
            return;
        }

        Optional<VirtualKey> authenticated = authenticator.authenticate(rawKey);
        if (authenticated.isEmpty()) {
            writeUnauthorized(response, "Invalid, revoked, or expired API key.");
            return;
        }
        authenticateAs(VirtualKeyPrincipal.from(authenticated.get()), request, response, filterChain);
    }

    /** Places the principal in the SecurityContext + MDC for the rest of the request, then continues. */
    private void authenticateAs(VirtualKeyPrincipal principal, HttpServletRequest request,
                                HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        MDC.put(RequestCorrelationFilter.MDC_TENANT_ID, principal.tenantId());

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new VirtualKeyAuthentication(principal));
        SecurityContextHolder.setContext(context);

        log.debug("authenticated key {} for tenant {}", principal.keyPrefix(), principal.tenantId());
        // SecurityContext is cleared by Spring Security's context holder filter; MDC by RequestCorrelationFilter.
        filterChain.doFilter(request, response);
    }

    private static String extractBearer(String header) {
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    private void writeUnauthorized(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(),
                Map.of("error", Map.of("message", message, "type", "authentication_error")));
    }
}
