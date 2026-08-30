package dev.pointsman.gateway.identity;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Mints and hashes {@link ApiKey} secrets. The token shape lives in {@link KeyFormat}; the
 * cryptography lives here.
 *
 * <h2>Key shape</h2>
 * {@code pointsman_{env}_{credentialId}_{secret}{crc}} - the credential id (8 hex) is generated
 * INDEPENDENTLY of the secret (32 hex, 128 bits from {@link SecureRandom}), because it becomes
 * the display prefix: what a list shows must reveal nothing of what a header carries. Handed to
 * the operator <em>once</em>, at issuance.
 *
 * <h2>What is stored</h2>
 * Never the raw key - only hex {@code HMAC-SHA256(pepper, raw)} ({@link #hash}) and the display
 * prefix. A fast KEYED hash (not bcrypt) is correct twice over: the secret is 128-bit random so
 * there is nothing to brute-force and slowness would tax every request - and the PEPPER, held in
 * configuration and never the database, means a database dump alone cannot verify guesses
 * offline (docs/project/design/platform/design.md 4.4).
 *
 * <h2>The pepper's two hard edges</h2>
 * <b>Missing at startup: refuse to start</b> - the constructor throws, naming the property.
 * Starting without it would silently store hashes a later-configured pepper can never verify,
 * corrupting every key issued in between. <b>Changed after keys exist: every key stops
 * verifying.</b> That is unavoidable by design and is documented at the property itself
 * (application.yml).
 */
@Component
public class ApiKeyFactory {

    private static final int SECRET_BYTES = 16;    // 128 bits → 32 hex chars
    private static final int CRED_ID_BYTES = 4;    // 8 hex chars, independent of the secret
    private static final HexFormat HEX = HexFormat.of();

    private final byte[] pepper;
    private final KeyFormat format;
    private final SecureRandom random = new SecureRandom();

    public ApiKeyFactory(@Value("${pointsman.auth.pepper:}") String pepper, KeyFormat format) {
        if (pepper == null || pepper.isBlank()) {
            throw new IllegalStateException("pointsman.auth.pepper must be set (env POINTSMAN_AUTH_PEPPER): "
                    + "keys hashed without a pepper can never verify once one is configured, so "
                    + "starting without it would corrupt every key issued in the meantime");
        }
        this.pepper = pepper.getBytes(StandardCharsets.UTF_8);
        this.format = format;
    }

    /** A freshly minted key: the raw secret to show once, plus what to persist. */
    public record GeneratedKey(String rawKey, String keyHash, String keyPrefix) {
    }

    public GeneratedKey newKey() {
        byte[] credIdBytes = new byte[CRED_ID_BYTES];
        random.nextBytes(credIdBytes);
        String credentialId = HEX.formatHex(credIdBytes);

        byte[] secretBytes = new byte[SECRET_BYTES];
        random.nextBytes(secretBytes);
        String secretHex = HEX.formatHex(secretBytes);

        String raw = format.compose(credentialId, secretHex);
        return new GeneratedKey(raw, hash(raw), format.displayPrefix(credentialId));
    }

    /** Hex HMAC-SHA256(pepper, raw) - computed identically at issuance and on every auth. */
    public String hash(String rawKey) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pepper, "HmacSHA256"));
            return HEX.formatHex(mac.doFinal(rawKey.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);   // mandated by the JCA - unreachable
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
