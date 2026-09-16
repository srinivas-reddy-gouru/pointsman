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
 * <p>Three separate ways a missing measurement used to read as a healthy one, each found by review rather than by
 * this harness:
 *
 * <ul>
 *   <li>a gauge absent from a successful scrape was written as 0, so "pending was zero in every sample" could only
 *       ever support "no sample RECORDED a waiter";</li>
 *   <li>a scrape that threw on gateway A abandoned the whole poll, so B was never scraped and neither absence was
 *       recorded anywhere - the series simply thinned;</li>
 *   <li>a scrape carrying no heap series at all returned 0 bytes from {@code heapUsed}, which the post-GC floor
 *       comparisons then read as a heap that had collapsed to nothing.</li>
 * </ul>
 *
 * <p>And the one that mattered most: none of it reached the verdict. A run could pass having measured no
 * connections, no threads and no descriptors, and then be quoted for its resource behaviour. Compilation does not
 * validate any of this, which is why these are behavioural.
 */
class TelemetryCoverageTest {

    @BeforeEach
    void resetCounters() {
        SoakScenario.promScrapeAttempts.clear();
        SoakScenario.promScrapeFailures.clear();
        SoakScenario.promMissing.clear();
    }

    private static void attempts(long n) {
        SoakScenario.promScrapeAttempts.put("http://a", new AtomicLong(n));
    }

    @Test
    @DisplayName("a run that never scraped has no resource evidence, and the verdict says so")
    void noScrapesAtAllIsNotCoverage() {
        assertThat(SoakScenario.telemetryFailure())
                .as("zero attempts is the strongest possible absence")
                .contains("no prometheus scrape was ever attempted");
    }

    @Test
    @DisplayName("full coverage passes: every required metric observed in every scrape")
    void fullCoveragePasses() {
        attempts(1000);
        assertThat(SoakScenario.telemetryFailure()).isNull();
    }

    @Test
    @DisplayName("a required metric absent from most scrapes fails the verdict, naming the metric")
    void aMissingRequiredMetricFailsTheVerdict() {
        attempts(1000);
        SoakScenario.promMissing.put("hikariPending", new AtomicLong(1000));   // absent from every scrape

        String problem = SoakScenario.telemetryFailure();
        assertThat(problem).as("this is the exact gauge the September incident turned on").isNotNull();
        assertThat(problem).contains("hikariPending").contains("required resource metrics were not observed");
    }

    @Test
    @DisplayName("scrapes that failed outright fail the verdict, rather than thinning the series silently")
    void failedScrapesFailTheVerdict() {
        attempts(1000);
        SoakScenario.promScrapeFailures.put("http://a", new AtomicLong(500));

        assertThat(SoakScenario.telemetryFailure())
                .contains("prometheus scrapes failed")
                .contains("500 of 1000");
    }

    @Test
    @DisplayName("a handful of absences is tolerated: the gate is coverage, not perfection")
    void rareAbsencesAreTolerated() {
        attempts(1000);
        SoakScenario.promMissing.put("openFds", new AtomicLong(5));      // 0.5%, under the 1% allowance
        SoakScenario.promScrapeFailures.put("http://a", new AtomicLong(5));

        assertThat(SoakScenario.telemetryFailure())
                .as("a gate that fails on any single missed sample would be turned off, not obeyed")
                .isNull();
    }

    @Test
    @DisplayName("every metric a resource claim rests on is required, not just the one that once failed")
    void theRequiredSetCoversTheClaim() {
        assertThat(SoakScenario.REQUIRED_METRICS)
                .containsExactlyInAnyOrder("hikariPending", "hikariActive", "hikariMax", "threads", "openFds");
    }

    /**
     * The first version of this test called {@code heapUsed("http://127.0.0.1:1")} and asserted that it threw.
     * It did - on connection refused - so it passed whether or not the empty-scrape rejection existed, and a
     * mutation deleting that rejection left it green. It tested the socket, not the rule. The parse is now
     * separable, so this drives the actual body.
     */
    @Test
    @DisplayName("a scrape body with no heap series is rejected: an unmeasured heap is not a heap of zero")
    void heapWithoutASeriesIsRejected() {
        String heapless = """
                # HELP jvm_threads_live_threads The current number of live threads
                jvm_threads_live_threads 96.0
                hikaricp_connections_pending 0.0
                """;
        assertThatThrownBy(() -> SoakScenario.parseHeap(heapless, "http://a"))
                .as("a body carrying other metrics but no heap series must not answer 0 bytes")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the heap was not measured");
    }

    @Test
    @DisplayName("a scrape body WITH heap series sums every area=heap line")
    void heapWithSeriesIsSummed() {
        String withHeap = """
                jvm_memory_used_bytes{area="heap",id="G1 Eden Space"} 1000.0
                jvm_memory_used_bytes{area="heap",id="G1 Old Gen"} 2000.0
                jvm_memory_used_bytes{area="nonheap",id="Metaspace"} 9999.0
                """;
        assertThat(SoakScenario.parseHeap(withHeap, "http://a"))
                .as("heap areas summed, nonheap ignored")
                .isEqualTo(3000L);
    }
}
