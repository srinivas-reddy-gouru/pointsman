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

    /** 15 September journal smoke: the watchdog aborted a run whose warmup had finished and whose ledger was draining. */
    @Test
    void theProgressWatchdogIgnoresQuietPhasesWithoutScheduledLoad() {
        assertThat(SoakScenario.stalled(false, 600_000, 90)).as("draining after a phase is not a stall").isFalse();
    }

    @Test
    void theProgressWatchdogStopsScheduledLoadThatCompletesNothing() {
        assertThat(SoakScenario.stalled(true, 90_001, 90)).isTrue();
        assertThat(SoakScenario.stalled(true, 90_000, 90)).as("the limit itself is not yet a stall").isFalse();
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

    // ── review of the 15 September soak: a run that did not do its work must fail, loudly and early ──

    @Test
    void aWarmupWhoseRequestsWereRefusedFailsTheRunBeforeMeasuring() {
        // The soak's actual warmup: tens of thousands of requests, almost all 503 budget_recovering.
        assertThat(SoakScenario.warmupFailure(36_004, 78, true)).contains("warmup unsuccessful");
        assertThat(SoakScenario.warmupFailure(0, 0, true)).contains("no requests");
        assertThat(SoakScenario.warmupFailure(60_000, 60_000, false)).contains("did not drain");
        assertThat(SoakScenario.warmupFailure(60_000, 59_990, true)).isNull();
    }

    @Test
    void insufficientOrUnfinishedLoadFailsEvenWithBalancedAccounting() {
        assertThat(SoakScenario.loadFailure(2_880_000, 36_004, 36_004, 36_004)).contains("insufficient load");
        assertThat(SoakScenario.loadFailure(2_880_000, 2_870_000, 2_869_000, 2_869_000)).contains("started");
        assertThat(SoakScenario.loadFailure(2_880_000, 2_870_000, 2_870_000, 2_860_000)).contains("completed");
        assertThat(SoakScenario.loadFailure(2_880_000, 2_870_000, 2_870_000, 2_870_000)).isNull();

        SoakScenario.statusCounts.put(200, new AtomicLong(100));
        var baseline = new SoakScenario.LedgerSnapshot(0, BigDecimal.ZERO, 0);
        var end = new SoakScenario.LedgerSnapshot(100, BigDecimal.valueOf(3_500, 6), 3_500);
        var starved = new SoakScenario.Report(Instant.EPOCH, 100, new SoakScenario.DrainResult(true, 10, end), baseline,
                0, 0, 0, 0, new SoakScenario.LoadCounts(2_880_000, 100, 100, 100));
        assertThat(starved.pass).as("100 balanced requests are not a four-hour soak").isFalse();
    }
}
