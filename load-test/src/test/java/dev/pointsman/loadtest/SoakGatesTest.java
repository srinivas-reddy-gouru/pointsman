package dev.pointsman.loadtest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Matching accounting is necessary, but an empty or failed workload is not a successful soak. */
class SoakGatesTest {
    @AfterEach
    void clearRunState() {
        SoakScenario.statusCounts.clear();
        SoakScenario.inFlight.set(0);
    }

    private SoakScenario.Report balancedReport(long successes) {
        // The fixture provider bills 35 microdollars per successful response.
        long micros = successes * 35;
        var baseline = new SoakScenario.LedgerSnapshot(0, BigDecimal.ZERO, 0);
        var end = new SoakScenario.LedgerSnapshot(successes, BigDecimal.valueOf(micros, 6), micros);
        return new SoakScenario.Report(Instant.EPOCH, successes,
                new SoakScenario.DrainResult(true, 10, end), baseline, 0, 0, 0, 0);
    }

    @Test
    void emptyWorkloadCannotPassEvenWhenZeroSpendMatches() {
        assertThat(balancedReport(0).pass).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 429, 500})
    void failedOrRefusedRequestsCannotHideBehindBalancedSuccessfulRequests(int status) {
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        SoakScenario.statusCounts.put(status, new AtomicLong(900));
        assertThat(balancedReport(100).pass).isFalse();
    }

    @Test
    void unfinishedRequestsCannotPassAtTheDrainDeadline() {
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        SoakScenario.inFlight.set(1);
        assertThat(balancedReport(100).pass).isFalse();
    }

    @Test
    void successfulDrainedTrafficWithMatchingAccountingPasses() {
        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        assertThat(balancedReport(100).pass).isTrue();
    }
}
