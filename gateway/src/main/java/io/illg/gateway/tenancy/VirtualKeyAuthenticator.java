package io.illg.gateway.tenancy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Resolves a presented raw virtual key to its {@link VirtualKey} row, with a short-lived cache so the
 * authentication hot path does not hit the database on every {@code /v1/**} request.
 *
 * <h2>How it works</h2>
 * <ol>
 *   <li>Hash the presented key (SHA-256 — see {@link VirtualKeyFactory}).</li>
 *   <li>Look it up by {@code key_hash}, memoised in a Caffeine cache with a 30-second TTL. The empty
 *       result for an unknown key is cached too, so a flood of bogus keys can't hammer the DB.</li>
 *   <li>Reject if the key is not {@link VirtualKey#isActive(Instant) active}. Note the
 *       <em>active</em> check (revoked / expired) is evaluated fresh on every call: expiry takes
 *       effect immediately, while a revocation propagates within the cache TTL (~30 s) — the standard
 *       latency/correctness trade for a key cache.</li>
 * </ol>
 */
@Service
public class VirtualKeyAuthenticator {

    private final VirtualKeyRepository keys;
    private final VirtualKeyFactory keyFactory;
    private final Cache<String, Optional<VirtualKey>> cache;

    public VirtualKeyAuthenticator(VirtualKeyRepository keys, VirtualKeyFactory keyFactory,
                                   @Value("${illg.auth.key-cache-ttl-seconds:30}") long ttlSeconds) {
        this.keys = keys;
        this.keyFactory = keyFactory;
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(ttlSeconds))
                .maximumSize(10_000)
                .build();
    }

    /**
     * Returns the active {@link VirtualKey} for a presented raw key, or empty if the key is missing,
     * unknown, revoked, or expired.
     */
    public Optional<VirtualKey> authenticate(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return Optional.empty();
        }
        String hash = keyFactory.hash(rawKey.trim());
        Optional<VirtualKey> found = cache.get(hash, keys::findByKeyHash);
        return found.filter(key -> key.isActive(Instant.now()));
    }

    /** Drops a key from the lookup cache so a revocation takes effect immediately rather than at TTL. */
    public void evict(String keyHash) {
        cache.invalidate(keyHash);
    }
}
