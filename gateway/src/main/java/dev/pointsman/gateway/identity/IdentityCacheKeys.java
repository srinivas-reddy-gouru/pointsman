package dev.pointsman.gateway.identity;

/**
 * One source of truth for the identity cache's Redis key names and the invalidation pub/sub channel,
 * shared by {@link IdentityResolver} (reads), {@link IdentityInvalidator} (publish + L2 delete), and
 * {@link IdentityInvalidationListener} (subscribe). Keeping them here prevents the resolver and the
 * invalidator from drifting onto different key names — a silent way revocation could stop working.
 */
final class IdentityCacheKeys {

    private IdentityCacheKeys() {
    }

    /** {@code key:meta:{keyHash}} (hex HMAC-SHA256) -> the resolved {@link IdentityBundle} as JSON (L2 positive cache). */
    /** Versioned on G09 (v2): a pre-G09 entry carries no expires_at, and reading it as
     *  never-expiring would reopen the window this slice closed. Old entries age out unread. */
    static final String META_PREFIX = "key:meta:v2:";

    /** The pre-G09 prefix. Never read; deleted alongside the current one so that, for the one
     *  release in which old and new instances share a Redis, an admin write on either side
     *  evicts the other's entry too. Remove with the next prefix bump. */
    static final String LEGACY_META_PREFIX = "key:meta:";

    /** {@code key:invalid:{keyHash}} -> a short-TTL marker that this hash is unknown (L2 negative cache). */
    static final String INVALID_PREFIX = "key:invalid:";

    /** Pub/sub channel; the message payload is the {@code key_hash} (HMAC-SHA256) of the key to evict from every L1. */
    static final String INVALIDATE_CHANNEL = "illg:identity:invalidate";
}
