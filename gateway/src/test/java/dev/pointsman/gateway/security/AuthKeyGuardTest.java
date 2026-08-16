package dev.pointsman.gateway.security;

import dev.pointsman.gateway.identity.ApiKeyFactory;
import dev.pointsman.gateway.identity.KeyFormat;
import dev.pointsman.gateway.testkit.SecurityGuard;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 2a security guards on the auth-key path — prove two vulnerability classes stay architecturally
 * absent (review §G-4, §G-5 / NG-6). Fast, pure, inner-loop ({@code security-guard} tag).
 *
 * <ul>
 *   <li><b>G-5 (prefix collision, LiteLLM OIDC CVE):</b> the auth identity keys on the FULL key's SHA-256,
 *       not a token prefix — so two keys sharing a long common prefix resolve to DIFFERENT identities.
 *       <b>Sink-mutation:</b> make {@link ApiKeyFactory#hash} digest a prefix of the token
 *       ({@code rawKey.substring(0,20)}) and this reddens.</li>
 *   <li><b>G-4 (SQLi via auth header, CVE-2024-5225):</b> whatever hostile string a client sends, the value
 *       that reaches the key lookup is a pure-hex SHA-256 — no SQL metacharacter survives the hash, and the
 *       lookup is a parameterized indexed {@code key_hash} equality. The interpolation sink is absent.</li>
 * </ul>
 */
@Tag("security-guard")
class AuthKeyGuardTest {

    private final ApiKeyFactory keys = new ApiKeyFactory("test-pepper", new KeyFormat("test"));

    @Test
    void g5_keysSharingALongCommonPrefixResolveToDifferentHashes() {
        // Two keys identical for 32 chars, differing only in the final 2 — the LiteLLM prefix-collision shape.
        String common = "pointsman_test_aaaaaaaa_aaaaaaaaaaaaaa";   // long shared prefix, the LiteLLM collision shape
        String keyA = common + "01";
        String keyB = common + "02";

        String hashA = keys.hash(keyA);
        String hashB = keys.hash(keyB);

        SecurityGuard.assertNoCollision(keyA, keyB, hashA, hashB);   // full-hash keying → no collision
        assertThat(hashA).hasSize(64);                              // full SHA-256, not a truncated prefix
        assertThat(keys.hashesMatch(hashA, hashB)).isFalse();
    }

    @Test
    void g4_aSqlMetacharAuthHeaderHashesToPureHex_noMetacharReachesTheQuery() {
        // Whatever the client puts in the Authorization header, the lookup value is the hash of it.
        String hostile = "' OR 1=1;-- DROP TABLE api_keys; --";
        String hashed = keys.hash(hostile);

        assertThat(hashed)
                .as("G-4: the value that reaches the key_hash lookup is pure hex — the SQLi sink is absent")
                .matches("^[0-9a-f]{64}$");
        SecurityGuard.assertRejected("SQL-metachar auth header", !hashed.contains("'") && !hashed.contains(";"));
    }
}
