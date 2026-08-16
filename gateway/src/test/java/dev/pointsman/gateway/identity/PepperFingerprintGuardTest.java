package dev.pointsman.gateway.identity;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The pepper fingerprint's pins (V36). Named mutation, proven RED then restored:
 *
 *  - M-ACCEPT-MISMATCH - tolerate a fingerprint mismatch at startup and the refusal pin
 *    reddens. A wrong pepper without this guard is a SILENT mass refusal: every key fails to
 *    verify and nothing points at the cause.
 */
@DataJpaTest
@org.springframework.test.context.ActiveProfiles("test")
class PepperFingerprintGuardTest {

    @Autowired PepperFingerprintRepository store;

    @Test
    void aFirstBootWithNoStoredFingerprintStoresOne_ratherThanRefusing() {
        store.deleteAll();
        assertThatCode(() -> new PepperFingerprintGuard(store, "the-pepper").afterPropertiesSet())
                .doesNotThrowAnyException();
        assertThat(store.findById(1)).isPresent();
        assertThat(store.findById(1).get().getFingerprint())
                .as("a one-way hash, revealing nothing of the pepper")
                .isEqualTo(PepperFingerprintGuard.fingerprintOf("the-pepper"))
                .doesNotContain("the-pepper");
    }

    @Test
    void aMatchingPepperStarts() {
        store.deleteAll();
        new PepperFingerprintGuard(store, "the-pepper").afterPropertiesSet();
        assertThatCode(() -> new PepperFingerprintGuard(store, "the-pepper").afterPropertiesSet())
                .doesNotThrowAnyException();
    }

    @Test
    void aMismatchedPepperRefusesToStart_namingThePropertyAndTheConsequence() {
        store.deleteAll();
        new PepperFingerprintGuard(store, "the-pepper").afterPropertiesSet();

        assertThatThrownBy(() -> new PepperFingerprintGuard(store, "a-changed-pepper").afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pointsman.auth.pepper")                       // names the property
                .hasMessageContaining("EVERY key would fail to verify")         // says the consequence
                .hasMessageContaining("delete the pepper_fingerprint row");     // the deliberate path
    }

    @Test
    void aBlankPepperIsNotThisGuardsRefusal() {
        // ApiKeyFactory refuses a blank pepper first; the guard neither stores nor throws.
        store.deleteAll();
        assertThatCode(() -> new PepperFingerprintGuard(store, "").afterPropertiesSet())
                .doesNotThrowAnyException();
        assertThat(store.findById(1)).isEmpty();
    }
}
