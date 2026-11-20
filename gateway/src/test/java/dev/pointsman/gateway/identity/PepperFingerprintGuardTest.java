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

    /**
     * Multi-instance slice C, finding M-6. On a FRESH database every instance saw an empty row and
     * wrote its own fingerprint at primary key 1, last write winning - so the one check that exists
     * to catch a fleet started with mismatched peppers was blind on exactly the database where a
     * mismatch is most likely, and the mismatched instance may already have passed it.
     *
     * <p>The race is staged rather than run: the repository answers EMPTY (this instance is inside
     * the window), the insert then violates the primary key (another instance got there first), and
     * the re-read returns the winner's row carrying a DIFFERENT pepper's fingerprint. The loser must
     * refuse, not pass. Before the fix there was no catch at all and the violation escaped as a
     * startup failure with no explanation of the real problem.
     */
    @Test
    void theLoserOfTheFirstWriteVerifiesAgainstTheWinnerRatherThanOverwritingIt() {
        var raced = org.mockito.Mockito.mock(PepperFingerprintRepository.class);
        String othersFingerprint = PepperFingerprintGuard.fingerprintOf("a-different-pepper");
        org.mockito.Mockito.when(raced.findById(1))
                .thenReturn(java.util.Optional.empty())                                  // inside the window
                .thenReturn(java.util.Optional.of(new PepperFingerprint(othersFingerprint)));   // the winner's row
        org.mockito.Mockito.when(raced.save(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("duplicate key value"));

        assertThatThrownBy(() -> new PepperFingerprintGuard(raced, "the-pepper").afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match the pepper this");
    }

    @Test
    void theLoserOfTheFirstWritePassesWhenTheFleetAgrees() {
        var raced = org.mockito.Mockito.mock(PepperFingerprintRepository.class);
        String sameFingerprint = PepperFingerprintGuard.fingerprintOf("the-pepper");
        org.mockito.Mockito.when(raced.findById(1))
                .thenReturn(java.util.Optional.empty())
                .thenReturn(java.util.Optional.of(new PepperFingerprint(sameFingerprint)));
        org.mockito.Mockito.when(raced.save(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("duplicate key value"));

        assertThatCode(() -> new PepperFingerprintGuard(raced, "the-pepper").afterPropertiesSet())
                .doesNotThrowAnyException();
    }
}
