package dev.pointsman.gateway.identity;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * The key format (docs/project/design/platform/design.md section 4.4), one place:
 *
 * <pre>
 * pointsman_live_a1b2c3d4_9f8e...5a69&lt;crc8&gt;
 * ^--^ ^--^ ^------^ ^----------------^
 *  |    |      |        the secret (32 hex) + CRC32 checksum (8 hex)
 *  |    |      the credential id - the key's OWN identifier, generated independently
 *  |    the environment this gateway will accept
 *  the product prefix
 * </pre>
 *
 * Every segment earns its place: the product prefix is what secret scanners key off; the
 * environment segment lets this gateway REFUSE a production key pasted into a test
 * configuration; the credential id is the display prefix ({@link #displayPrefix}), so what a
 * list shows reveals NOTHING of the secret; the checksum lets a scanner (and this parser)
 * recognise a real key with high confidence, refused here BEFORE any lookup.
 */
@Component
public class KeyFormat {

    public static final String PRODUCT = "pointsman";

    private static final Pattern ENV = Pattern.compile("[a-z0-9]{1,12}");
    private static final Pattern CRED_ID = Pattern.compile("[0-9a-f]{8}");
    private static final Pattern TAIL = Pattern.compile("[0-9a-f]{40}");   // 32 secret + 8 crc

    private final String environment;

    public KeyFormat(@Value("${pointsman.auth.key-environment:}") String environment) {
        // No default, on purpose. This used to be ':test', and four documents said the property was
        // never defaulted while the code quietly was: a deployment that omitted the variable minted
        // pointsman_test_... keys. Through compose the variable arrived present-and-empty and the
        // pattern check refused it; through a bare JVM or a manifest that left it out, nothing did.
        if (environment == null || environment.isBlank()) {
            throw new IllegalStateException("pointsman.auth.key-environment must be set (env "
                    + "POINTSMAN_KEY_ENVIRONMENT): 'live' for production, 'test' otherwise. Every key "
                    + "carries this segment (pointsman_live_..., pointsman_test_...) and a gateway refuses "
                    + "keys minted for the other environment, so starting without it would have to guess - "
                    + "and a production gateway that guessed 'test' would mint test-marked keys that no "
                    + "live gateway will ever accept");
        }
        if (!ENV.matcher(environment).matches()) {
            throw new IllegalStateException("pointsman.auth.key-environment must be 1-12 of [a-z0-9]"
                    + " (e.g. 'live', 'test'); was: '" + environment + "'");
        }
        this.environment = environment;
    }

    public String environment() {
        return environment;
    }

    /** The full token for a fresh credential: body + CRC32 of the body, appended. */
    public String compose(String credentialId, String secretHex) {
        String body = PRODUCT + "_" + environment + "_" + credentialId + "_" + secretHex;
        return body + crc8(body);
    }

    /** What lists and logs show - the credential's own identifier, NO part of the secret. */
    public String displayPrefix(String credentialId) {
        return PRODUCT + "_" + environment + "_" + credentialId;
    }

    /** One parse for every door. Checked in order: shape, checksum, environment. */
    public Parsed parse(String raw) {
        if (raw == null) {
            return new Malformed();
        }
        String[] parts = raw.split("_", -1);
        if (parts.length != 4
                || !PRODUCT.equals(parts[0])
                || !ENV.matcher(parts[1]).matches()
                || !CRED_ID.matcher(parts[2]).matches()
                || !TAIL.matcher(parts[3]).matches()) {
            return new Malformed();
        }
        String body = raw.substring(0, raw.length() - 8);
        if (!crc8(body).equals(raw.substring(raw.length() - 8))) {
            return new BadChecksum();
        }
        if (!environment.equals(parts[1])) {
            return new WrongEnvironment(parts[1]);
        }
        return new Ok(parts[2]);
    }

    static String crc8(String body) {
        CRC32 crc = new CRC32();
        crc.update(body.getBytes(StandardCharsets.US_ASCII));
        return "%08x".formatted(crc.getValue());
    }

    public sealed interface Parsed permits Ok, Malformed, BadChecksum, WrongEnvironment { }

    /** A well-formed key of THIS environment; {@code credentialId} is its display identity. */
    public record Ok(String credentialId) implements Parsed { }

    /** Not this product's token shape at all. */
    public record Malformed() implements Parsed { }

    /** Right shape, wrong checksum - a corruption or a guess, refused before any lookup. */
    public record BadChecksum() implements Parsed { }

    /** A real key for a DIFFERENT environment - the refusal names both sides. */
    public record WrongEnvironment(String keyEnvironment) implements Parsed { }
}
