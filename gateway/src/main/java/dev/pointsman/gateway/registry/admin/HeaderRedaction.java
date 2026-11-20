package dev.pointsman.gateway.registry.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code extra_headers} values, redacted for the surfaces that leave the write path — the import
 * plan's diff and the export document. The key survives (WHICH header), a truncated SHA-256 of the
 * value survives (DID it change), the value itself never does.
 *
 * <p><b>Ruling: redaction wins over round-trip fidelity.</b> A header-carrying export cannot be
 * re-imported to reproduce the exported state — {@link RegistryProviderAdminService#validate}
 * refuses the sentinel on the way back in (re-enter the real value) instead of writing it as a
 * literal. An export that faithfully reproduces a leaked secret is faithfully reproducing a bug,
 * and the omission is documented in place: the sentinel sits exactly where the value would.
 *
 * <p>Redaction is name-blind on purpose. The credential-shaped NAME refusal (see
 * {@code CREDENTIAL_SHAPED_HEADERS}) is not a secret boundary — a secret under an unlisted name
 * passes it — so every value is redacted here, not just suspicious ones. The structural fix,
 * {@code env:} indirection on header values (closing the stored row and the snapshot too), is
 * filed for after the tools arc.
 */
final class HeaderRedaction {

    /** ASCII sentinel prefix; {@link #isRedacted} matches on it. */
    static final String PREFIX = "[redacted sha256/";

    private HeaderRedaction() { }

    /** Each value becomes {@code [redacted sha256/xxxxxxxxxxxx]} (12 hex chars); {} stays {}. */
    static Map<String, Object> redact(Map<?, ?> headers) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (headers != null) {
            headers.forEach((k, v) -> out.put(String.valueOf(k),
                    PREFIX + digest(String.valueOf(v)) + "]"));
        }
        return out;
    }

    static boolean isRedacted(Object value) {
        return value instanceof String s && s.startsWith(PREFIX);
    }

    /**
     * String.valueOf before hashing makes the digest stable across JSONB numeric round-trips
     * (Integer vs Long both digest as "1") — no phantom diffs from type shifts. Truncated and
     * unsalted: enough to answer "did it change", and for the secrets this protects (pasted
     * tokens, high-entropy) offline guessing against 6 bytes of hash is not the weak point.
     */
    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 6);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
