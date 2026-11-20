package dev.pointsman.gateway.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Where a journal-admission refusal spends its time (bounded-journal follow-up 2, 28 Sep 2026; diagnostic only - it
 * changes no refusal or settlement behaviour). A request refused {@code 503 accounting_unavailable} at journal
 * admission passes through stages whose durations the fault experiments could not separate: the work before the
 * refusal (auth, limits, reservation, routing, the journal's own admission decision), the release of its admission
 * ({@code abandon()}), and the failure-row write - itself a NEW journal identity that may be refused again, or admitted
 * and then wait for an I/O permit while storage is slow.
 *
 * <p>One timer, {@code gateway.journal.refusal.stage}, with fixed service-level buckets and three bounded tags:
 * {@code stage} (to_refusal, abandon, failure_row, total), {@code path} (sync, stream) and {@code outcome} (the
 * failure row's: written, refused, failed, skipped; {@code n/a} where it does not apply). No request identity is ever a
 * tag. For per-request attribution, refusals slower than {@value #SLOW_MS} ms are sampled to the log - at most ONE line a
 * second with the suppressed count, carrying the gateway request id (the {@code X-Pointsman-Request-ID} value) - so a
 * refusal storm cannot become a log storm.
 */
@Component
public class JournalRefusalDiagnostics {

    private static final Logger log = LoggerFactory.getLogger(JournalRefusalDiagnostics.class);
    /** The sampling threshold for the per-request line: well above a clean refusal (tens of ms), below the tail seen. */
    static final long SLOW_MS = 1_000;
    static final String TO_REFUSAL_MS = "pointsman.journalRefusal.toRefusalMs";
    static final String ABANDON_MS = "pointsman.journalRefusal.abandonMs";
    private static final Duration[] BUCKETS = {
            Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3),
            Duration.ofSeconds(5), Duration.ofSeconds(10)};

    private final MeterRegistry meters;
    private CleanRefusalEvidence evidence;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEvidence(CleanRefusalEvidence evidence) { this.evidence = evidence; }

    /** Only called after the controller's no-obligation branch has completed cleanup. */
    public void cleanRefusal(java.util.UUID requestId, String reason, String path, int status) {
        if (evidence != null && reason != null) evidence.offer(requestId, reason, path, status);
    }
    private final RateLimitedLog slowLog = new RateLimitedLog(1_000);

    public JournalRefusalDiagnostics(MeterRegistry meters) {
        this.meters = meters;
    }

    /** True for a journal refusal of a NEW identity (io_saturated, capacity, epoch ring) - nothing else is timed here. */
    public static boolean isAdmissionRefusal(Throwable e) {
        return dev.pointsman.gateway.tenancy.UsageJournal.isAdmissionRefusal(e);   // the one typed classification
    }

    private Timer timer(String stage, String path, String outcome) {
        return Timer.builder("gateway.journal.refusal.stage")
                .description("Duration of each stage of a request refused at journal admission")
                .tags("stage", stage, "path", path, "outcome", outcome)
                .serviceLevelObjectives(BUCKETS)
                .register(meters);
    }

    /** Synchronous path, controller catch: the refusal has just surfaced (receipt -> here) and abandon() took abandonNanos. */
    public void refusedInController(jakarta.servlet.http.HttpServletRequest request, Throwable e, long surfacedAtMs,
                                    long abandonNanos) {
        if (request == null || !isAdmissionRefusal(e)) return;
        Long start = receipt(request);
        if (start != null) {
            long toRefusal = Math.max(0, surfacedAtMs - start);
            request.setAttribute(TO_REFUSAL_MS, toRefusal);
            timer("to_refusal", "sync", "n/a").record(toRefusal, TimeUnit.MILLISECONDS);
        }
        long abandonMs = TimeUnit.NANOSECONDS.toMillis(abandonNanos);
        request.setAttribute(ABANDON_MS, abandonMs);
        timer("abandon", "sync", "n/a").record(abandonNanos, TimeUnit.NANOSECONDS);
    }

    /** Synchronous path, exception handler: the failure-row attempt finished; the response is about to be written. */
    public void completedSync(jakarta.servlet.http.HttpServletRequest request, String failureRowOutcome, long failureRowNanos) {
        if (request == null) return;
        timer("failure_row", "sync", failureRowOutcome).record(failureRowNanos, TimeUnit.NANOSECONDS);
        Long start = receipt(request);
        if (start == null) return;
        long total = Math.max(0, System.currentTimeMillis() - start);
        timer("total", "sync", failureRowOutcome).record(total, TimeUnit.MILLISECONDS);
        if (total >= SLOW_MS) {
            sample("sync", request.getAttribute(RequestCorrelationFilter.GATEWAY_REQUEST_ID),
                    request.getAttribute(TO_REFUSAL_MS), request.getAttribute(ABANDON_MS), failureRowOutcome,
                    TimeUnit.NANOSECONDS.toMillis(failureRowNanos), total);
        }
    }

    /** Stream path: a stream refused inside its pipeline wrote (or tried to write) its failure row at the settlement. */
    public void completedStream(long receiptMs, java.util.UUID gatewayRequestId, String failureRowOutcome, long failureRowNanos) {
        timer("failure_row", "stream", failureRowOutcome).record(failureRowNanos, TimeUnit.NANOSECONDS);
        long total = Math.max(0, System.currentTimeMillis() - receiptMs);
        timer("total", "stream", failureRowOutcome).record(total, TimeUnit.MILLISECONDS);
        if (total >= SLOW_MS) {
            sample("stream", gatewayRequestId, null, null, failureRowOutcome, TimeUnit.NANOSECONDS.toMillis(failureRowNanos), total);
        }
    }

    private void sample(String path, Object gatewayRequestId, Object toRefusalMs, Object abandonMs, String failureRow,
                        long failureRowMs, long totalMs) {
        String suffix = slowLog.allow("slow");
        if (suffix == null) return;
        log.info("slow journal-admission refusal: path={} gateway_request_id={} to_refusal_ms={} abandon_ms={} "
                        + "failure_row={} failure_row_ms={} total_ms={}{}",
                path, gatewayRequestId, toRefusalMs == null ? "-" : toRefusalMs, abandonMs == null ? "-" : abandonMs,
                failureRow, failureRowMs, totalMs, suffix);
    }

    private static Long receipt(jakarta.servlet.http.HttpServletRequest request) {
        return request.getAttribute(RequestCorrelationFilter.REQUEST_START_MS) instanceof Long s ? s : null;
    }
}
