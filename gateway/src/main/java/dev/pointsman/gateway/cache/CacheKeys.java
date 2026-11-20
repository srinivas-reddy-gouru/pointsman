package dev.pointsman.gateway.cache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * Hashing helpers for cache keys. All keys are SHA-256 based and rendered as lower-case hex.
 *
 * <p>The L1 composite key binds, in order: {@code tenantId | version-salt | modelKey | part-prints}.
 * The tenant prefix is non-negotiable (build-plan invariant #2) and the version salt enables a
 * clean global invalidation on a deliberate behaviour change ({@code docs/semantic-cache.md} E14).
 */
public final class CacheKeys {

    private CacheKeys() { }

    /** SHA-256 of {@code utf8(s)}. */
    public static byte[] sha256(String s) {
        return digest().digest(s.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Composite L1 key = hex( SHA-256( tenant | version | modelKey | print_0 | print_1 | … ) ).
     *
     * @param tenantId   tenant scope ({@code "_anon"} before auth lands)
     * @param version    cache version salt
     * @param modelKey   exact model string (or routing family)
     * @param partPrints per-part fingerprint bytes, in canonical order
     */
    public static String composite(String tenantId, String version, String modelKey,
                                   List<byte[]> partPrints) {
        MessageDigest md = digest();
        md.update((tenantId + "|" + version + "|" + modelKey + "|").getBytes(StandardCharsets.UTF_8));
        for (byte[] p : partPrints) {
            md.update(p);
            md.update((byte) '|');
        }
        return hex(md.digest());
    }

    /** Lower-case hex encoding. */
    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the JLS to be present on every JVM.
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
