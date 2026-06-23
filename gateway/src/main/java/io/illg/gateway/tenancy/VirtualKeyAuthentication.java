package io.illg.gateway.tenancy;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * The Spring Security {@code Authentication} placed in the {@code SecurityContext} after a virtual
 * key authenticates a {@code /v1/**} request. It carries the {@link VirtualKeyPrincipal} so the
 * controller can resolve the tenant and enforce per-key scope, and grants the
 * {@code ROLE_VIRTUAL_KEY} authority that distinguishes data-plane callers from control-plane admins.
 */
public class VirtualKeyAuthentication extends AbstractAuthenticationToken {

    private final transient VirtualKeyPrincipal principal;

    public VirtualKeyAuthentication(VirtualKeyPrincipal principal) {
        super(List.of(new SimpleGrantedAuthority("ROLE_VIRTUAL_KEY")));
        this.principal = principal;
        setAuthenticated(true);
    }

    public VirtualKeyPrincipal principal() {
        return principal;
    }

    @Override
    public Object getCredentials() {
        return null;   // the raw key is never retained past authentication
    }

    @Override
    public Object getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal.keyPrefix();
    }
}
