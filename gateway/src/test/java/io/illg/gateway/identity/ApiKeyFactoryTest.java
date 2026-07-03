package io.illg.gateway.identity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link ApiKeyFactory} — key shape, prefix, and hash contract (ported from the
 *  legacy {@code VirtualKeyFactoryTest} at the cutover; the contract is identical). */
class ApiKeyFactoryTest {

    private final ApiKeyFactory factory = new ApiKeyFactory();

    @Test
    void newKeyHasExpectedShape() {
        ApiKeyFactory.GeneratedKey k = factory.newKey();

        assertThat(k.rawKey()).startsWith("sk-illg-");
        // "sk-illg-" (8) + 32 hex chars
        assertThat(k.rawKey()).hasSize(40);
        assertThat(k.rawKey().substring(8)).matches("[0-9a-f]{32}");
        // display prefix is the first 8 hex chars of the random part
        assertThat(k.keyPrefix()).hasSize(8).isEqualTo(k.rawKey().substring(8, 16));
        // stored hash is a 64-char hex SHA-256 of the whole raw key
        assertThat(k.keyHash()).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(k.keyHash()).isEqualTo(factory.hash(k.rawKey()));
    }

    @Test
    void successiveKeysAreUnique() {
        assertThat(factory.newKey().rawKey()).isNotEqualTo(factory.newKey().rawKey());
    }

    @Test
    void hashIsDeterministic() {
        String raw = "sk-illg-0123456789abcdef0123456789abcdef";
        assertThat(factory.hash(raw)).isEqualTo(factory.hash(raw));
        assertThat(factory.hash(raw)).isNotEqualTo(factory.hash(raw + "x"));
    }
}
