package io.illg.gateway.identity;

import io.illg.gateway.tenancy.AdminException;
import io.illg.gateway.tenancy.GatewayUserPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Visibility guard for key-level admin endpoints whose URL carries only a {@code keyId} (no
 * {@code orgId} path variable for SpEL to compare against): an org-scoped principal (TENANT_ADMIN)
 * may only see keys of their own org — the same scoping semantics the
 * {@code /admin/organizations/{orgId}/...} endpoints get from the path variable.
 *
 * <p><b>Convention: 404, never 403.</b> A foreign-org key and a nonexistent key produce the SAME
 * {@code not_found_error} response, so cross-tenant probing cannot confirm that a key id exists
 * outside the caller's org. Every future key-scoped endpoint should call
 * {@link #requireVisibleToPrincipal} to inherit this. (A global ADMIN — {@code orgId == null} — is
 * unrestricted; a truly missing key then 404s in the service itself, with the identical message.)
 */
@Component("keyScope")
public class KeyScope {

    private final ApiKeyRepository apiKeys;

    public KeyScope(ApiKeyRepository apiKeys) {
        this.apiKeys = apiKeys;
    }

    /** Throws the standard not-found (404) unless the key exists and is visible to the caller. */
    public void requireVisibleToPrincipal(UUID keyId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal principal
                && principal.getOrgId() != null) {
            boolean visible = apiKeys.findById(keyId)
                    .map(key -> principal.getOrgId().equals(key.getOrgId()))
                    .orElse(false);
            if (!visible) {
                // Byte-identical to the service's own unknown-key 404 — foreign and missing look the same.
                throw AdminException.notFound("unknown key " + keyId);
            }
        }
    }
}
