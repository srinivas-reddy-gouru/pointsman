package dev.pointsman.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.ErrorEnvelope;
import dev.pointsman.gateway.tenancy.AdminSessionState;
import dev.pointsman.gateway.tenancy.GatewayUserPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Runs after session context loading, before CSRF or any handler. Never registered globally. */
final class AdminSessionFreshnessFilter extends OncePerRequestFilter {
    private final ObjectProvider<AdminSessionState> states;
    private final ObjectMapper mapper;
    AdminSessionFreshnessFilter(ObjectProvider<AdminSessionState> states, ObjectMapper mapper) {
        this.states = states; this.mapper = mapper;
    }
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        var session = request.getSession(false);
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (!"/admin/auth/login".equals(request.getServletPath()) && session != null && auth != null
                && auth.getPrincipal() instanceof GatewayUserPrincipal principal) {
            String current;
            try { current = states.getObject().current(principal); }
            catch (RuntimeException unavailable) {
                // A database outage must not silently grant access using a cached principal.
                reject(response, 503, "Authentication is temporarily unavailable.", "service_unavailable");
                return;
            }
            if (current == null || !Objects.equals(current, session.getAttribute(AdminSessionState.ATTRIBUTE))) {
                session.invalidate();
                SecurityContextHolder.clearContext();
                reject(response, 401, "Please sign in again.", "session_expired");
                return;
            }
        }
        chain.doFilter(request, response);
    }
    private void reject(HttpServletResponse response, int status, String message, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        mapper.writeValue(response.getWriter(), ErrorEnvelope.of(message, "authentication_error", null, code));
    }
}
