package dev.pointsman.gateway.cache;

import java.util.UUID;

/**
 * Cache-namespace scoping. The scope is the tenant partition folded into every cache key
 * ({@link CacheKeys#composite}), keeping one tenant's answers out of another's (invariant #2).
 *
 * <h2>C-1 — anonymous isolation (2026-07-06 ruling: per-caller salt)</h2>
 * Under {@code require-virtual-key=false} every anonymous caller would otherwise share the constant
 * {@code _anon} scope, so two different anonymous users sending the same prompt collide and user B reads
 * user A's completion. {@link #anonScope()} appends a <b>per-request salt</b>, so each anonymous request
 * gets a unique namespace — no anon-to-anon sharing. The deliberate cost (ruled: safety over efficiency):
 * anonymous traffic no longer benefits from cross-request caching, and its writes are self-only. This does
 * NOT touch rate-limit / usage / budget scoping — those key off the identity bundle, not this string.
 */
public final class CacheScopes {

    /** The anonymous scope prefix (kept greppable; the salt follows it). */
    public static final String ANON_PREFIX = "_anon";

    private CacheScopes() { }

    /** A fresh per-request anonymous cache scope: {@code _anon:<uuid>}. Call once per request. */
    public static String anonScope() {
        return ANON_PREFIX + ":" + UUID.randomUUID();
    }
}
