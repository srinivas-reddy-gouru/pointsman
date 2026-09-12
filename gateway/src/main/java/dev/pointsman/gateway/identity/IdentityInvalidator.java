package dev.pointsman.gateway.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The <b>publisher</b> half of cross-instance cache invalidation, called by {@link IdentityAdminService}
 * on every mutating path — key revoke/suspend/limit changes (one hash) and parent status/limit changes
 * (the enumerated fan-out set of every key beneath the parent).
 *
 * <p>Per hash it does two things atomically-enough for correctness: deletes both L2 entries (so any
 * instance that misses L1 re-reads Postgres rather than a stale L2 bundle), then publishes the key hash on
 * the invalidation channel so {@link IdentityInvalidationListener} on <em>every</em> instance evicts its
 * L1. TTL remains the backstop if a message is missed (e.g. an instance was down during the publish).
 *
 * <h2>Large parents — per-sha, deliberately no coarse flush</h2>
 * A parent mutation fans out one message per child key, chunked ({@value #CHUNK} per batch: one multi-key
 * {@code DEL} + one pipelined publish round trip). The blast radius stays proportional to the change —
 * subscribers do an exact O(1) L1 evict per hash, and only the affected parent's keys re-resolve (lazily,
 * on their next request). A coarse "flush everything" message would instead stampede <em>every</em>
 * tenant's key on <em>every</em> instance back to Postgres because one unrelated org was suspended. A
 * 5,000-key org costs ~10 batches of admin-path Redis work (milliseconds); above
 * {@value #LARGE_FAN_OUT_WARN} keys a WARN flags that an epoch-versioned namespace scheme (O(1)
 * invalidation, v0.2+ roadmap) is worth building before such parents are routine.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class IdentityInvalidator {

    private static final Logger log = LoggerFactory.getLogger(IdentityInvalidator.class);

    /** Hashes per Redis batch: one {@code DEL} of {@code 2×CHUNK} keys + {@code CHUNK} pipelined publishes. */
    private static final int CHUNK = 500;

    /** Above this many child keys, WARN — the signal to consider the epoch-based scheme (v0.2+). */
    private static final int LARGE_FAN_OUT_WARN = 10_000;

    private final AuthRedis redis;

    public IdentityInvalidator(AuthRedis redis) {
        this.redis = redis;
    }

    /**
     * Invalidate the cached identity for the key with the given HMAC-SHA256 hash, everywhere.
     *
     * @param keyHash the {@code key_hash} (hex HMAC-SHA256 under the pepper) of the affected key
     */
    public void invalidate(String keyHash) {
        // 1. Drop L2 so no instance can serve a stale bundle / negative marker from Redis.
        redis.del(IdentityCacheKeys.META_PREFIX + keyHash, IdentityCacheKeys.INVALID_PREFIX + keyHash,
                IdentityCacheKeys.LEGACY_META_PREFIX + keyHash);   // a pre-G09 instance's entry, during a rollout
        // 2. Tell every instance (including this one) to evict its in-process L1 entry.
        redis.publish(IdentityCacheKeys.INVALIDATE_CHANNEL, keyHash);
    }

    /**
     * Invalidate every hash in the fan-out set — the parent-mutation path. Same per-hash semantics as
     * {@link #invalidate(String)} (DEL both L2 entries, publish for L1), batched: per {@value #CHUNK}
     * hashes, one multi-key {@code DEL} and one pipelined publish round trip.
     */
    public void invalidateAll(List<String> keyHashes) {
        if (keyHashes.isEmpty()) {
            return;
        }
        if (keyHashes.size() >= LARGE_FAN_OUT_WARN) {
            log.warn("Identity fan-out of {} key hashes — consider the epoch-versioned invalidation scheme "
                    + "(v0.2 roadmap) if parents this large are becoming routine", keyHashes.size());
        }
        for (int from = 0; from < keyHashes.size(); from += CHUNK) {
            List<String> chunk = keyHashes.subList(from, Math.min(from + CHUNK, keyHashes.size()));
            String[] l2Keys = new String[chunk.size() * 3];
            int i = 0;
            for (String sha : chunk) {
                l2Keys[i++] = IdentityCacheKeys.META_PREFIX + sha;
                l2Keys[i++] = IdentityCacheKeys.INVALID_PREFIX + sha;
                l2Keys[i++] = IdentityCacheKeys.LEGACY_META_PREFIX + sha;   // see invalidate(String)
            }
            redis.del(l2Keys);                                              // L2 first — same order as single-sha
            redis.publishAll(IdentityCacheKeys.INVALIDATE_CHANNEL, chunk);  // then every instance's L1
        }
    }
}
