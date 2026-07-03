package io.illg.gateway.identity;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Mints and hashes {@link ApiKey} secrets (the identity-package successor to the legacy
 * {@code VirtualKeyFactory}).
 *
 * <h2>Key shape</h2>
 * A raw key is {@code sk-illg-} followed by 32 lowercase hex chars — 16 bytes (128 bits) from a
 * {@link SecureRandom}. Handed to the operator <em>once</em>, at issuance.
 *
 * <h2>What is stored</h2>
 * Never the raw key — only the hex {@code SHA-256} ({@link #hash}) and an 8-char display
 * {@code key_prefix}. A single fast SHA-256 (not bcrypt) is correct: the key is 128-bit random
 * (nothing to brute-force) and the lookup is on the request hot path.
 */
@Component
public class ApiKeyFactory {

    /** All raw keys carry this prefix so they are recognisable and greppable in client code. */
    public static final String KEY_PREFIX = "sk-illg-";

    private static final int RANDOM_BYTES = 16;   // 128 bits → 32 hex chars
    private static final HexFormat HEX = HexFormat.of();

    private final SecureRandom random = new SecureRandom();

    /** A freshly minted key: the raw secret to show once, plus what to persist. */
    public record GeneratedKey(String rawKey, String keyHash, String keyPrefix) {
    }

    public GeneratedKey newKey() {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        String randomHex = HEX.formatHex(bytes);
        String raw = KEY_PREFIX + randomHex;
        return new GeneratedKey(raw, hash(raw), randomHex.substring(0, 8));
    }

    /** Hex SHA-256 of a raw key — computed identically at issuance and on every auth. */
    public String hash(String rawKey) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(rawKey.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);   // mandated by the JLS — unreachable
        }
    }

    /**
     * Constant-time comparison of two hex hashes — for parity with the spec's "constant-time compare"
     * requirement. The hot-path lookup is by indexed {@code key_hash} equality in Postgres, so this is a
     * defensive helper for any in-process hash comparison.
     */
    public boolean hashesMatch(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
