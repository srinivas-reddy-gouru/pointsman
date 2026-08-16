package dev.pointsman.gateway.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Deterministic, FORMAT-VALID test-environment tokens for tests that mock the resolver (V35:
 * the filter parses the format before any lookup, so an arbitrary literal bearer no longer
 * reaches a mocked {@code resolve}). Same name, same token - stable within and across tests -
 * with a correct checksum from the real composer.
 */
public final class TestTokens {

    private static final KeyFormat FORMAT = new KeyFormat("test");

    private TestTokens() {
    }

    public static String token(String name) {
        String hex = sha256Hex(name);
        return FORMAT.compose(hex.substring(0, 8), hex.substring(8, 40));
    }

    private static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
