package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.tenancy.GatewayUserPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.UUID;

/**
 * The session boundary for the key doors (V34): the ONE place a request's acting account id is
 * read. A personal key's owner comes from here and only here — request bodies carry no owner
 * field, and one supplied anyway is ignored as an unknown property.
 */
final class Sessions {

    private Sessions() {
    }

    /** The authenticated admin's account id; null when unauthenticated (the authz floor refuses first). */
    static UUID accountId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p
                ? p.getAccountId() : null;
    }
}
