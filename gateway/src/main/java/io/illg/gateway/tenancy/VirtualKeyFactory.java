package io.illg.gateway.tenancy;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Mints and hashes {@link VirtualKey} secrets.
 *
 * <h2>Key shape</h2>
 * A raw key is {@code sk-illg-} followed by 32 lowercase hex characters — 16 bytes (128 bits) drawn
 * from a {@link SecureRandom}. That is the value handed to the operator <em>once</em>, at issuance.
 *
 * <h2>What the gateway stores</h2>
 * Never the raw key. {@link #newKey()} returns a {@link GeneratedKey} carrying:
 * <ul>
 *   <li>{@code keyHash} — the hex SHA-256 of the whole raw string (including the {@code sk-illg-}
 *       prefix). The {@code VirtualKeyAuthFilter} (step&nbsp;3) hashes the presented bearer token via
 *       {@link #hash(String)} and looks the row up by this value, so a DB leak yields no usable key.
 *       A single fast SHA-256 — not bcrypt — is correct here: the key is 128-bit random (nothing to
 *       brute-force) and this runs on the request hot path.</li>
 *   <li>{@code keyPrefix} — the first 8 hex characters, kept in clear text purely so an operator can
 *       recognise the key in a list ({@code sk-illg-ab12cd34…}) without ever seeing the secret again.</li>
 * </ul>
 */
@Component
public class VirtualKeyFactory {

    /** All raw keys carry this prefix so they are recognisable and greppable in client code. */
    public static final String KEY_PREFIX = "sk-illg-";

    private static final int RANDOM_BYTES = 16;   // 128 bits of entropy → 32 hex chars
    private static final HexFormat HEX = HexFormat.of();

    private final SecureRandom random = new SecureRandom();

    /** A freshly minted key: the raw secret to show once, plus what to persist. */
    public record GeneratedKey(String rawKey, String keyHash, String keyPrefix) {
    }

    /** Generates a new random key and the derived hash + display prefix. */
    public GeneratedKey newKey() {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        String randomHex = HEX.formatHex(bytes);          // 32 chars
        String raw = KEY_PREFIX + randomHex;
        return new GeneratedKey(raw, hash(raw), randomHex.substring(0, 8));
    }

    /**
     * Hex SHA-256 of a raw key. Used both at issuance and by the auth filter so that a presented
     * bearer token and the stored {@code key_hash} are computed identically.
     */
    public String hash(String rawKey) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(rawKey.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the JLS on every JVM — unreachable.
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}
