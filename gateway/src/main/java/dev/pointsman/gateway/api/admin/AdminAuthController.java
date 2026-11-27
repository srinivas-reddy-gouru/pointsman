package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.tenancy.GatewayUserPrincipal;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.WorkspaceMembership;
import dev.pointsman.gateway.tenancy.WorkspaceMembershipRepository;
import dev.pointsman.gateway.tenancy.WorkspaceRole;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Human-session auth for the control plane (G-2): the UI logs in ONCE and rides an HttpOnly,
 * SameSite=Strict session cookie — the password never lives in the browser past this request
 * (unlike HTTP Basic, which re-sends it on every call and therefore has to be stored client-side).
 *
 * <ul>
 *   <li>{@code POST /admin/auth/login} — verifies credentials through the SAME
 *       {@code AuthenticationManager} the Basic path uses ({@code AdminUserDetailsService} →
 *       bcrypt), so {@code LoginThrottle}'s event-driven lockout applies to both mechanisms
 *       identically. Success mints the session + CSRF cookie and returns the {@code /me} payload.</li>
 *   <li>{@code POST /admin/auth/logout} — invalidates the session server-side (instant revocation —
 *       the reason sessions beat JWTs here).</li>
 *   <li>{@code GET /admin/auth/me} — who am I: account, org role, orgId, workspace memberships.
 *       The UI boots from this instead of storing identity client-side.</li>
 * </ul>
 *
 * <p>Every auth failure is the same 401 {@code invalid_credentials} — wrong password, unknown
 * username, disabled account, and throttle-locked are indistinguishable to the caller, so the
 * endpoint is not a username oracle.
 */
@RestController
@RequestMapping("/admin/auth")
public class AdminAuthController {

    private final AuthenticationConfiguration authenticationConfiguration;
    private final WorkspaceMembershipRepository memberships;
    private final dev.pointsman.gateway.tenancy.AdminSessionState sessionState;
    private final SecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();

    public AdminAuthController(AuthenticationConfiguration authenticationConfiguration,
                               WorkspaceMembershipRepository memberships,
                               dev.pointsman.gateway.tenancy.AdminSessionState sessionState) {
        this.authenticationConfiguration = authenticationConfiguration;
        this.memberships = memberships;
        this.sessionState = sessionState;
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) { }

    public record MembershipView(UUID workspaceId, WorkspaceRole role) {
        static MembershipView from(WorkspaceMembership m) {
            return new MembershipView(m.getWorkspaceId(), m.getWorkspaceRole());
        }
    }

    /** The identity payload the UI boots from — returned by login and {@code /me} identically. */
    public record MeResponse(UUID accountId, String username, Role role, UUID orgId,
                             List<MembershipView> workspaces) {
        static MeResponse from(GatewayUserPrincipal principal, List<WorkspaceMembership> memberships) {
            return new MeResponse(principal.getAccountId(), principal.getUsername(),
                    principal.getRole(), principal.getOrgId(),
                    memberships.stream().map(MembershipView::from).toList());
        }
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest body,
                                   HttpServletRequest request, HttpServletResponse response) {
        Authentication result;
        try {
            AuthenticationManager manager = authenticationConfiguration.getAuthenticationManager();
            result = manager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(body.username(), body.password()));
        } catch (AuthenticationException rejected) {
            // One indistinguishable 401 for every failure mode (no username/lock oracle). The
            // AuthenticationManager has already published the failure event → LoginThrottle counts it.
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(dev.pointsman.gateway.api.ErrorEnvelope.of(
                            "Invalid username or password.", "authentication_error", null,
                            "invalid_credentials"));
        } catch (Exception unavailable) {
            // AuthenticationConfiguration.getAuthenticationManager() is declared throws Exception.
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(dev.pointsman.gateway.api.ErrorEnvelope.of(
                            "Authentication is temporarily unavailable.", "service_unavailable",
                            null, null));
        }

        GatewayUserPrincipal principal = (GatewayUserPrincipal) result.getPrincipal();
        final String stamp;
        try { stamp = sessionState.current(principal); }
        catch (RuntimeException unavailable) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(dev.pointsman.gateway.api.ErrorEnvelope.of("Authentication is temporarily unavailable.",
                            "service_unavailable", null, null));
        }
        if (stamp == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(dev.pointsman.gateway.api.ErrorEnvelope.of("Invalid username or password.",
                            "authentication_error", null, "invalid_credentials"));
        }

        // Session-fixation defence: any session that existed before authentication gets a new id.
        HttpSession preLogin = request.getSession(false);
        if (preLogin != null) {
            request.changeSessionId();
        }

        // Persist the authenticated context into the session (Spring Security 6 requires the
        // explicit save when authenticating outside the filter pipeline).
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(result);
        SecurityContextHolder.setContext(context);
        contextRepository.saveContext(context, request, response);
        request.getSession().setAttribute(dev.pointsman.gateway.tenancy.AdminSessionState.ATTRIBUTE, stamp);

        // Materialise the deferred CSRF token so the XSRF-TOKEN cookie ships on THIS response —
        // the SPA needs it in hand before its first mutating call.
        CsrfToken csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        if (csrf != null) {
            csrf.getToken();
        }

        return ResponseEntity.ok(MeResponse.from(principal,
                memberships.findByAccountId(principal.getAccountId())));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();   // server-side kill: the cookie's id is dead immediately
        }
        SecurityContextHolder.clearContext();
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public ResponseEntity<?> me() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof GatewayUserPrincipal principal)) {
            // Unreachable behind chain 1's role gate, but never assume the chain from inside it.
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(dev.pointsman.gateway.api.ErrorEnvelope.of(
                            "Not authenticated.", "authentication_error", null, null));
        }
        return ResponseEntity.ok(MeResponse.from(principal,
                memberships.findByAccountId(principal.getAccountId())));
    }
}
