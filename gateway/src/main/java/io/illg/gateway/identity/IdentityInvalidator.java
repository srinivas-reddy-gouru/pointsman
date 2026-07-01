package io.illg.gateway.identity;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The <b>publisher</b> half of cross-instance cache invalidation. When a key is revoked, its limits
 * change, or a parent's status changes, the admin layer calls {@link #invalidate(String)} (wired into
 * the admin API at the cutover, step 5) so the change takes effect immediately rather than waiting out
 * the cache TTL.
 *
 * <p>It does two things atomically-enough for correctness: deletes both L2 entries (so any instance that
 * misses L1 re-reads Postgres rather than a stale L2 bundle), then publishes the key hash on the
 * invalidation channel so {@link IdentityInvalidationListener} on <em>every</em> instance evicts its L1.
 * TTL remains the backstop if a message is missed (e.g. an instance was down during the publish).
 */
@Component
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "true")
public class IdentityInvalidator {

    private final AuthRedis redis;

    public IdentityInvalidator(AuthRedis redis) {
        this.redis = redis;
    }

    /**
     * Invalidate the cached identity for the key with the given SHA-256 hash, everywhere.
     *
     * @param keyHash the {@code key_hash} (SHA-256) of the affected key
     */
    public void invalidate(String keyHash) {
        // 1. Drop L2 so no instance can serve a stale bundle / negative marker from Redis.
        redis.del(IdentityCacheKeys.META_PREFIX + keyHash, IdentityCacheKeys.INVALID_PREFIX + keyHash);
        // 2. Tell every instance (including this one) to evict its in-process L1 entry.
        redis.publish(IdentityCacheKeys.INVALIDATE_CHANNEL, keyHash);
    }
}
