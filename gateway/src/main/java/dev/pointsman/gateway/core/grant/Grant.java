package dev.pointsman.gateway.core.grant;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The single authorization record (design.md Part 5.1): one principal holds one role at one
 * scope, optionally until an expiry. That is the whole of authorization; nothing else is
 * consulted.
 *
 * <p>The stored table carries more (source, granted_by, revoked_at); the decision needs only
 * this. Revocation is a load-time filter - a revoked grant is simply never handed to the
 * decision - while expiry is the one time-dependent part, so it is evaluated at decision time
 * against the injected instant.
 */
public record Grant(UUID principalId, UUID scopeId, Role role, Instant expiresAt) {

    public Grant {
        Objects.requireNonNull(principalId, "principalId");
        Objects.requireNonNull(scopeId, "scopeId");
        Objects.requireNonNull(role, "role");
        // expiresAt is deliberately nullable: null means the grant does not expire
    }

    /** Alive at the given instant: no expiry, or an expiry still in the future (design 5.3). */
    public boolean aliveAt(Instant at) {
        return expiresAt == null || expiresAt.isAfter(at);
    }
}
