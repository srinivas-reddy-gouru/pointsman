package dev.pointsman.gateway.tenancy;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * The {@link UserDetails} implementation returned by {@link AdminUserDetailsService} for every
 * control-plane login.
 *
 * <p>Unlike Spring Security's built-in {@code User} class, this exposes the gateway-specific
 * {@link #getOrgId()} and {@link #getRole()} fields so that {@code @PreAuthorize} SpEL
 * expressions on {@code /admin/**} endpoints can reference them directly:
 *
 * <pre>
 * {@code @PreAuthorize("hasRole('ADMIN') or "
 *     + "(hasRole('TENANT_ADMIN') and authentication.principal.orgId == #orgId)")}
 * </pre>
 *
 * <p>{@code orgId} is {@code null} for global {@link Role#ADMIN} accounts (no org scope);
 * non-null for {@link Role#TENANT_ADMIN} and {@link Role#VIEWER}.
 */
public final class GatewayUserPrincipal implements UserDetails {

    private final UUID accountId;
    private final String username;
    private final String passwordHash;
    private final Role role;
    private final UUID orgId;
    private final boolean enabled;
    private final long sessionVersion;

    private GatewayUserPrincipal(UUID accountId, String username, String passwordHash, Role role,
                                  UUID orgId, boolean enabled, long sessionVersion) {
        this.accountId = accountId;
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
        this.orgId = orgId;
        this.enabled = enabled;
        this.sessionVersion = sessionVersion;
    }

    /** Builds a principal from a persisted {@link AdminAccount}. */
    public static GatewayUserPrincipal from(AdminAccount account) {
        return new GatewayUserPrincipal(
                account.getId(),
                account.getUsername(),
                account.getPasswordHash(),
                account.getRole(),
                account.getOrgId(),
                account.isEnabled(), account.getSessionVersion());
    }

    /**
     * The {@link AdminAccount} row id — the key {@link WorkspaceMembership} grants hang off
     * (additive; the workspace-level scoping gate resolves memberships by it).
     */
    public long getSessionVersion() { return sessionVersion; }

    public UUID getAccountId() {
        return accountId;
    }

    /**
     * The org this principal is scoped to. {@code null} for global {@link Role#ADMIN} accounts.
     * Exposed for SpEL: {@code authentication.principal.orgId}.
     */
    public UUID getOrgId() {
        return orgId;
    }

    /** The raw {@link Role} enum value. Exposed for SpEL: {@code authentication.principal.role}. */
    public Role getRole() {
        return role;
    }

    // ── UserDetails ──────────────────────────────────────────────────────────────

    @Override
    public String getUsername() {
        return username;
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }
}
