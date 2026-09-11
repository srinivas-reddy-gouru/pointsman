package dev.pointsman.gateway.identity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The key format's pins (V35 - the clean break; docs/project/design/platform/design.md 4.4). Named mutations,
 * each proven RED then restored:
 *
 *  - M-PREFIX-FROM-SECRET - derive the credential id from the secret again
 *    (credId = secret.substring(0, 8)) and the no-secret-in-prefix pin reddens: the secret
 *    segment would contain the prefix's credential id.
 *  - M-NO-PEPPER - hash without the pepper (plain SHA-256 of the raw key) and the
 *    different-pepper pin reddens: two factories with different peppers would agree.
 */
class ApiKeyFactoryTest {

    private static final KeyFormat FORMAT = new KeyFormat("test");
    private final ApiKeyFactory factory = new ApiKeyFactory("test-pepper", FORMAT);

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("a blank or absent pepper refuses at construction, naming the property and the variable")
    void aBlankPepperRefuses() {
        for (String pepper : new String[] {null, "", "   "}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ApiKeyFactory(pepper, FORMAT))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("pointsman.auth.pepper")
                    .hasMessageContaining("POINTSMAN_AUTH_PEPPER");
        }
    }

    @Test
    void aGeneratedKeyCarriesEnvironmentCredentialIdAndAValidChecksum() {
        ApiKeyFactory.GeneratedKey k = factory.newKey();

        // pointsman_test_{8 hex}_{32 hex secret}{8 hex crc} - 4 underscore segments
        assertThat(k.rawKey()).matches("pointsman_test_[0-9a-f]{8}_[0-9a-f]{40}");
        // its own parser accepts it and reads back the credential id
        KeyFormat.Parsed parsed = FORMAT.parse(k.rawKey());
        assertThat(parsed).isInstanceOf(KeyFormat.Ok.class);
        assertThat(((KeyFormat.Ok) parsed).credentialId()).isEqualTo(k.keyPrefix().substring("pointsman_test_".length()));
    }

    @Test
    void theDisplayedPrefixContainsNoPartOfTheSecret() {
        ApiKeyFactory.GeneratedKey k = factory.newKey();
        String credentialId = k.keyPrefix().substring("pointsman_test_".length());
        String secretSegment = k.rawKey().substring(k.keyPrefix().length() + 1, k.rawKey().length() - 8);

        assertThat(k.keyPrefix()).isEqualTo("pointsman_test_" + credentialId);
        assertThat(secretSegment)
                .as("the credential id is generated INDEPENDENTLY of the secret - a prefix cut"
                        + " from the secret would reappear inside it")
                .hasSize(32)
                .doesNotContain(credentialId);
    }

    @Test
    void aCorruptedChecksumParsesAsBadChecksum_neverOk() {
        String raw = factory.newKey().rawKey();
        char last = raw.charAt(raw.length() - 1);
        String corrupted = raw.substring(0, raw.length() - 1) + (last == '0' ? '1' : '0');
        assertThat(FORMAT.parse(corrupted)).isInstanceOf(KeyFormat.BadChecksum.class);
    }

    @Test
    void aKeyFromAnotherEnvironmentParsesAsWrongEnvironment_namingIt() {
        String liveKey = new ApiKeyFactory("test-pepper", new KeyFormat("live")).newKey().rawKey();
        KeyFormat.Parsed parsed = FORMAT.parse(liveKey);
        assertThat(parsed).isInstanceOf(KeyFormat.WrongEnvironment.class);
        assertThat(((KeyFormat.WrongEnvironment) parsed).keyEnvironment()).isEqualTo("live");
    }

    @Test
    void theHashUsesThePepper_soADatabaseDumpAloneCannotVerify() {
        String raw = factory.newKey().rawKey();
        ApiKeyFactory otherPepper = new ApiKeyFactory("a-different-pepper", FORMAT);

        assertThat(factory.hash(raw))
                .as("two peppers, two hash worlds - the wrong pepper must FAIL to verify")
                .isNotEqualTo(otherPepper.hash(raw));
        assertThat(factory.hashesMatch(factory.hash(raw), otherPepper.hash(raw))).isFalse();
        // and the right pepper is deterministic, of course
        assertThat(factory.hash(raw)).isEqualTo(factory.hash(raw));
    }

    @Test
    void startupRefusesWhenThePepperIsAbsent_namingTheProperty() {
        assertThatThrownBy(() -> new ApiKeyFactory("", FORMAT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pointsman.auth.pepper");
        assertThatThrownBy(() -> new ApiKeyFactory(null, FORMAT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pointsman.auth.pepper");
    }

    @Test
    void successiveKeysAreUnique() {
        assertThat(factory.newKey().rawKey()).isNotEqualTo(factory.newKey().rawKey());
    }
}
