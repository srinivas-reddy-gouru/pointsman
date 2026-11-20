package dev.pointsman.loadtest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * THE RESOURCE TELEMETRY, AND WHAT ITS ABSENCE IS ALLOWED TO MEAN.
 *
 * <p>Six separate ways a missing measurement read as a healthy one, every one found by review rather than by this
 * harness:
 *
 * <ul>
 *   <li>a gauge absent from a successful scrape was written as 0, so "pending was zero in every sample" could
 *       only ever support "no sample RECORDED a waiter";</li>
 *   <li>a scrape that threw on gateway A abandoned the whole poll, so B was never scraped and neither absence was
 *       recorded - the series simply thinned;</li>
 *   <li>a scrape carrying no heap series returned 0 bytes, which the post-GC floor comparison read as a heap that
 *       had collapsed to nothing;</li>
 *   <li>none of it reached the verdict, so a run could pass having measured nothing and then be quoted for its
 *       resource behaviour;</li>
 *   <li>coverage was summed across BOTH endpoints, so a replica that stopped answering hid behind the one that
 *       did not;</li>
 *   <li>coverage was failures over ATTEMPTS, and attempts only rise when the poller runs - so a poller that died
 *       after one good scrape reported flawless coverage for a four-hour window.</li>
 * </ul>
 *
 * <p>And NaN or +Inf, which Prometheus emits legitimately, parsed straight through into the series as readings.
 */
class TelemetryCoverageTest {

    private static final String A = "http://localhost:8080";
    private static final String B = "http://localhost:8081";
    /** Four hours at the 15-second cadence: the window the last soak actually measured. */
    private static final long WINDOW = 4 * 60 * 60;
    private static final long EXPECTED = WINDOW / SoakScenario.POLL_INTERVAL_SECONDS;

    @BeforeEach
    void resetCounters() {
        SoakScenario.promScrapeAttempts.clear();
        SoakScenario.promScrapeFailures.clear();
        SoakScenario.promMissing.clear();
    }

    private static void attempts(String base, long n) {
        SoakScenario.promScrapeAttempts.put(base, new AtomicLong(n));
    }

    private static void bothHealthy() {
        attempts(A, EXPECTED);
        attempts(B, EXPECTED);
    }

    @Test
    @DisplayName("a run that never scraped has no resource evidence, and the verdict says so")
    void noScrapesAtAllIsNotCoverage() {
        assertThat(SoakScenario.telemetryFailure(WINDOW))
                .contains("no prometheus scrape was ever attempted");
    }

    @Test
    @DisplayName("full coverage on both replicas passes")
    void fullCoveragePasses() {
        bothHealthy();
        assertThat(SoakScenario.telemetryFailure(WINDOW)).isNull();
    }

    /** The property that a summed denominator destroyed: one blind replica, one healthy one. */
    @Test
    @DisplayName("coverage is judged PER REPLICA: a blind B cannot hide behind a healthy A")
    void oneReplicaGoingBlindFailsEvenWhenTheOtherIsPerfect() {
        attempts(A, EXPECTED);
        attempts(B, EXPECTED);
        SoakScenario.promMissing.put(SoakScenario.missingKey(B, "hikariPending"), new AtomicLong(EXPECTED));

        String problem = SoakScenario.telemetryFailure(WINDOW);
        assertThat(problem).as("summing across endpoints would have diluted this to 50%").isNotNull();
        assertThat(problem).contains(B).contains("hikariPending");
        assertThat(problem).doesNotContain(A + ":");
    }

    @Test
    @DisplayName("a replica that was never scraped at all fails, even if the other was scraped perfectly")
    void aReplicaNeverScrapedFails() {
        attempts(A, EXPECTED);
        attempts(B, 0);
        assertThat(SoakScenario.telemetryFailure(WINDOW)).contains(B).contains("never scraped");
    }

    /** The property that judging against attempts destroyed. */
    @Test
    @DisplayName("one good scrape then hours of silence is NOT coverage, however clean its failure rate")
    void aPollerThatStoppedEarlyFailsCoverage() {
        attempts(A, 1);      // one successful scrape, then the poller died
        attempts(B, 1);

        String problem = SoakScenario.telemetryFailure(WINDOW);
        assertThat(problem)
                .as("1 of 1 attempts succeeded, which the old rule read as flawless")
                .isNotNull();
        assertThat(problem).contains("of about " + EXPECTED + " expected samples");
    }

    @Test
    @DisplayName("a sampler that ran for most of the window is accepted: the gate is coverage, not perfection")
    void mostlyCompleteSamplingIsAccepted() {
        attempts(A, (long) (EXPECTED * 0.95));
        attempts(B, (long) (EXPECTED * 0.95));
        assertThat(SoakScenario.telemetryFailure(WINDOW)).isNull();
    }

    @Test
    @DisplayName("scrapes that failed outright fail the verdict for that replica")
    void failedScrapesFailTheVerdict() {
        bothHealthy();
        SoakScenario.promScrapeFailures.put(A, new AtomicLong(EXPECTED / 2));

        assertThat(SoakScenario.telemetryFailure(WINDOW)).contains(A).contains("of scrapes failed");
    }

    @Test
    @DisplayName("a handful of absences is tolerated")
    void rareAbsencesAreTolerated() {
        bothHealthy();
        SoakScenario.promMissing.put(SoakScenario.missingKey(A, "openFds"), new AtomicLong(2));
        SoakScenario.promScrapeFailures.put(B, new AtomicLong(2));
        assertThat(SoakScenario.telemetryFailure(WINDOW)).isNull();
    }

    @Test
    @DisplayName("every metric a resource claim rests on is required, not just the one that once failed")
    void theRequiredSetCoversTheClaim() {
        assertThat(SoakScenario.REQUIRED_METRICS)
                .containsExactlyInAnyOrder("hikariPending", "hikariActive", "hikariMax", "threads", "openFds");
    }

    // ── the parse ────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a scrape body with no heap series is rejected: an unmeasured heap is not a heap of zero")
    void heapWithoutASeriesIsRejected() {
        String heapless = """
                jvm_threads_live_threads 96.0
                hikaricp_connections_pending 0.0
                """;
        assertThatThrownBy(() -> SoakScenario.parseHeap(heapless, A))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the heap was not measured");
    }

    @Test
    @DisplayName("a scrape body WITH heap series sums every area=heap line and ignores nonheap")
    void heapWithSeriesIsSummed() {
        String withHeap = """
                jvm_memory_used_bytes{area="heap",id="G1 Eden Space"} 1000.0
                jvm_memory_used_bytes{area="heap",id="G1 Old Gen"} 2000.0
                jvm_memory_used_bytes{area="nonheap",id="Metaspace"} 9999.0
                """;
        assertThat(SoakScenario.parseHeap(withHeap, A)).isEqualTo(3000L);
    }

    /** NaN and the infinities are values Prometheus really emits; none of them is an observation. */
    @Test
    @DisplayName("non-finite and unparseable readings are refused, not stored as measurements")
    void nonFiniteReadingsAreNotObservations() {
        assertThat(SoakScenario.finite("NaN")).as("an uninitialised summary").isNull();
        assertThat(SoakScenario.finite("+Inf")).as("an unbounded bucket").isNull();
        assertThat(SoakScenario.finite("-Inf")).isNull();
        assertThat(SoakScenario.finite("")).isNull();
        assertThat(SoakScenario.finite("unavailable")).isNull();
        assertThat(SoakScenario.finite("0.0")).isEqualTo(0.0);
        assertThat(SoakScenario.finite("1234.5")).isEqualTo(1234.5);
    }

    @Test
    @DisplayName("a heap series of NaN is not a heap reading")
    void nonFiniteHeapIsNotAReading() {
        String nanHeap = """
                jvm_memory_used_bytes{area="heap",id="G1 Eden Space"} NaN
                """;
        assertThatThrownBy(() -> SoakScenario.parseHeap(nanHeap, A))
                .as("parseHeap must not total NaN into a byte count")
                .isInstanceOf(Exception.class);
    }
}
