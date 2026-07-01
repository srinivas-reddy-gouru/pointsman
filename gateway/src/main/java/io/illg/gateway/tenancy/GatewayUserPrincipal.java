package io.illg.gateway.tenancy;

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
 * {@link #getTenantId()} and {@link #getRole()} fields so that {@code @PreAuthorize} SpEL
 * expressions on {@code /admin/**} endpoints can reference them directly:
 *
 * <pre>
 * {@code @PreAuthorize("hasRole('ADMIN') or "
 *     + "(hasRole('TENANT_ADMIN') and authentication.principal.tenantId == #tenantId)")}
 * </pre>
 *
 * <p>{@code tenantId} is {@code null} for global {@link Role#ADMIN} accounts (no tenant scope);
 * non-null for {@link Role#TENANT_ADMIN} and {@link Role#VIEWER}.
 */
public final class GatewayUserPrincipal implements UserDetails {

    private final String username;
    private final String passwordHash;
    private final Role role;
    private final UUID tenantId;
    private final boolean enabled;

    private GatewayUserPrincipal(String username, String passwordHash, Role role,
                                  UUID tenantId, boolean enabled) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
        this.tenantId = tenantId;
        this.enabled = enabled;
    }

    /** Builds a principal from a persisted {@link AdminAccount}. */
    public static GatewayUserPrincipal from(AdminAccount account) {
        return new GatewayUserPrincipal(
                account.getUsername(),
                account.getPasswordHash(),
                account.getRole(),
                account.getTenantId(),
                account.isEnabled());
    }

    /**
     * The tenant this principal is scoped to. {@code null} for global {@link Role#ADMIN} accounts.
     * Exposed for SpEL: {@code authentication.principal.tenantId}.
     */
    public UUID getTenantId() {
        return tenantId;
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
