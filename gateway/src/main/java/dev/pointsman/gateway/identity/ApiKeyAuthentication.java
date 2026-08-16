package dev.pointsman.gateway.identity;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * The Spring Security {@code Authentication} placed in the {@code SecurityContext} after an API key
 * authenticates a {@code /v1/**} request. It carries the resolved {@link IdentityBundle} so the rate
 * limiter and controller read limits + scopes directly off the authentication — a <b>single resolve per
 * request</b>, with no second lookup downstream. Grants {@code ROLE_API_KEY} to distinguish data-plane
 * callers from control-plane admins.
 */
public class ApiKeyAuthentication extends AbstractAuthenticationToken {

    private final transient IdentityBundle identity;

    public ApiKeyAuthentication(IdentityBundle identity) {
        super(List.of(new SimpleGrantedAuthority("ROLE_API_KEY")));
        this.identity = identity;
        setAuthenticated(true);
    }

    /** The resolved identity + thresholds — the single source downstream reads (never re-resolved). */
    public IdentityBundle identity() {
        return identity;
    }

    @Override
    public Object getCredentials() {
        return null;   // the raw key is never retained past authentication
    }

    @Override
    public Object getPrincipal() {
        return identity;
    }

    @Override
    public String getName() {
        return identity != null && identity.keyId() != null ? identity.keyId().toString() : "_anon";
    }
}
