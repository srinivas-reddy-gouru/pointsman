package dev.pointsman.gateway.routing.jev;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static dev.pointsman.gateway.routing.jev.JevAlertCriteria.Verdict.FIRING;
import static dev.pointsman.gateway.routing.jev.JevAlertCriteria.Verdict.INSUFFICIENT_TRAFFIC;
import static dev.pointsman.gateway.routing.jev.JevAlertCriteria.Verdict.QUIET;
import static dev.pointsman.gateway.routing.jev.JevAlertCriteria.Verdict.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The alert predicates against the four shapes the handoff names: no traffic, hints only, a sustained failure, a missing observation. */
class JevAlertCriteriaTest {

    private final JevAlertCriteria c = JevAlertCriteria.SHIPPED;

    @Test void zeroTrafficIsNotAnOutage() {
        assertThat(c.dependencyFailing(0L, 0L)).isEqualTo(INSUFFICIENT_TRAFFIC);
        assertThat(c.admissionRefusing(0L, 0L)).isEqualTo(INSUFFICIENT_TRAFFIC);
    }

    @Test void hintOnlyTrafficMakesNoAttemptsAndCannotFireTheDependencyAlert() {
        // Every request carried a valid X-Task-Type: decisions climb, invocations and attempts do not.
        assertThat(c.dependencyFailing(0L, 0L)).isEqualTo(INSUFFICIENT_TRAFFIC);
        assertThat(c.telemetryMissing(true, true)).as("the decision series exists, so telemetry is not missing").isEqualTo(QUIET);
    }

    @Test void aSustainedUpstreamFailureFiresOnceThereIsEnoughVolume() {
        assertThat(c.dependencyFailing(30L, 30L)).isEqualTo(FIRING);
        assertThat(c.dependencyFailing(20L, 11L)).as("11/20 > 0.5").isEqualTo(FIRING);
        assertThat(c.dependencyFailing(20L, 10L)).as("exactly the ratio is not above it").isEqualTo(QUIET);
        assertThat(c.dependencyFailing(19L, 19L)).as("total failure below the volume floor stays a page-free signal on the dashboard").isEqualTo(INSUFFICIENT_TRAFFIC);
        assertThat(c.admissionRefusing(100L, 51L)).isEqualTo(FIRING);
        assertThat(c.admissionRefusing(100L, 50L)).isEqualTo(QUIET);
    }

    @Test void validAbstentionsAndIntentionalSkipsAreNeverInTheFailureNumerator() {
        // The predicate takes the failed count only; a window of 100 abstentions with 0 failures is
        // quiet, and the wiring test pins that the YAML numerator is outcome="failed".
        assertThat(c.dependencyFailing(100L, 0L)).isEqualTo(QUIET);
        assertThat(c.admissionRefusing(100L, 0L)).isEqualTo(QUIET);
    }

    @Test void aMissingObservationIsUnknownNeverHealthy() {
        assertThat(c.dependencyFailing(null, 5L)).isEqualTo(UNKNOWN);
        assertThat(c.dependencyFailing(50L, null)).isEqualTo(UNKNOWN);
        assertThat(c.admissionRefusing(null, null)).isEqualTo(UNKNOWN);
        assertThat(c.dependencyFailing(10L, 11L)).as("a numerator above its denominator is a broken query, not a quiet one").isEqualTo(UNKNOWN);
        assertThat(c.telemetryMissing(null, true)).isEqualTo(UNKNOWN);
        assertThat(c.telemetryMissing(true, null)).isEqualTo(UNKNOWN);
    }

    @Test void anEnabledStrategyWithNoDecisionSeriesFiresAndAnOffOneIsQuiet() {
        assertThat(c.telemetryMissing(true, false)).isEqualTo(FIRING);
        assertThat(c.telemetryMissing(false, false)).isEqualTo(QUIET);
        assertThat(c.telemetryMissing(false, null)).as("off needs no series").isEqualTo(QUIET);
    }

    @Test void theShippedNumbersAreWhatTheRulesSpellAndInvalidCriteriaAreRefused() {
        assertThat(c.windowLabel()).isEqualTo("10m");
        assertThat(c.telemetryAbsentLabel()).isEqualTo("15m");
        assertThat(c.minimumAttempts()).isEqualTo(20);
        assertThat(c.failedRatio()).isEqualTo(0.5);
        assertThat(c.refusedRatio()).isEqualTo(0.5);
        assertThatThrownBy(() -> new JevAlertCriteria(Duration.ZERO, 20, .5, .5, Duration.ofMinutes(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JevAlertCriteria(Duration.ofMinutes(1), 0, .5, .5, Duration.ofMinutes(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JevAlertCriteria(Duration.ofMinutes(1), 1, 1.5, .5, Duration.ofMinutes(1))).isInstanceOf(IllegalArgumentException.class);
    }
}
