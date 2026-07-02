package io.illg.gateway.identity;

import io.illg.gateway.tenancy.GatewayUserPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * SpEL helper for {@code @PreAuthorize} on key-level admin endpoints whose URL carries only a
 * {@code keyId} (no {@code orgId} path variable to compare against): resolves the key's org and
 * compares it to the authenticated principal's org — the same TENANT_ADMIN scoping semantics the
 * {@code /admin/organizations/{orgId}/...} endpoints get from the path variable. One indexed
 * control-plane lookup; a missing key returns {@code false} (the endpoint then 403s — the caller
 * learns nothing about whether the key exists outside their org).
 */
@Component("keyScope")
public class KeyScope {

    private final ApiKeyRepository apiKeys;

    public KeyScope(ApiKeyRepository apiKeys) {
        this.apiKeys = apiKeys;
    }

    /** True iff the key exists and belongs to the calling principal's org. */
    public boolean ownedByPrincipalOrg(UUID keyId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof GatewayUserPrincipal principal)
                || principal.getOrgId() == null) {
            return false;
        }
        return apiKeys.findById(keyId)
                .map(key -> principal.getOrgId().equals(key.getOrgId()))
                .orElse(false);
    }
}
