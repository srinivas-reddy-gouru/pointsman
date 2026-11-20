package dev.pointsman.gateway.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Optional, bounded diagnostic evidence, NOT a durable accounting ledger. The response thread only offers to
 * memory. A stopped process or blocked log sink can lose evidence; absence always remains unexplained. A verifier
 * must also join the client outcome, released reservations, zero dispatch/usage and mandatory provider receipts.
 * No prompt, tenant credential, provider response or request id metric label is emitted. */
@Component
@ConditionalOnProperty(name = "pointsman.usage.refusal-evidence.enabled", havingValue = "true")
public final class CleanRefusalEvidence implements AutoCloseable {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CleanRefusalEvidence.class);
    private static final Set<String> REASONS = Set.of("capacity", "io_saturated", "ring_exhausted",
            "epoch_create_timeout", "epoch_create_failed", "admission_wait_timeout", "admission_wait_full",
            "admission_cancelled", "admission_closed",
            "manifest_unrecorded");   // fast-refusal (9 Nov 2026): the reservation manifest's clean pre-send refusal; stage 147 showed the
                                     // closed vocabulary must grow with RequestAdmission.cleanPreSendRefusalReason or offer() throws into the response
    public record Evidence(int version, UUID boot, long sequence, UUID requestId, String reason, String path,
                           int status, boolean cleanupReturned) { }
    private final UUID boot = UUID.randomUUID();
    private final AtomicLong sequence = new AtomicLong();
    private final ArrayBlockingQueue<Evidence> queue;
    private final Counter offered, emitted, overflow, stopped, failed;
    private final Consumer<Evidence> sink;
    private volatile boolean closing;
    private Thread worker;

    @org.springframework.beans.factory.annotation.Autowired
    public CleanRefusalEvidence(MeterRegistry meters,
            @Value("${pointsman.usage.refusal-evidence.capacity:4096}") int capacity) {
        this(meters, capacity, e -> log.info("clean_refusal_v1 boot={} sequence={} request_id={} reason={} path={} status={} cleanup_returned=true",
                e.boot(), e.sequence(), e.requestId(), e.reason(), e.path(), e.status()));
    }

    CleanRefusalEvidence(MeterRegistry meters, int capacity, Consumer<Evidence> sink) {
        if (capacity < 1 || capacity > 100_000) throw new IllegalArgumentException("refusal-evidence.capacity must be 1..100000");
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.sink = sink;
        offered = meters.counter("gateway.journal.refusal.evidence", "outcome", "offered");
        emitted = meters.counter("gateway.journal.refusal.evidence", "outcome", "emitted");
        overflow = meters.counter("gateway.journal.refusal.evidence", "outcome", "overflow");
        stopped = meters.counter("gateway.journal.refusal.evidence", "outcome", "shutdown");
        failed = meters.counter("gateway.journal.refusal.evidence", "outcome", "sink_failed");
        meters.gauge("gateway.journal.refusal.evidence.queued", queue, ArrayBlockingQueue::size);
    }

    @jakarta.annotation.PostConstruct
    synchronized void start() {
        if (worker != null || closing) return;
        worker = Thread.ofVirtual().name("clean-refusal-evidence").start(this::drain);
    }

    /** Call only after the typed refusal/no-provider-obligation decision AND reservation/slot cleanup returned.
     * Cleanup returning is not a database attestation: the offline verifier must independently check its rows. */
    public synchronized boolean offer(UUID requestId, String reason, String path, int status) {
        if (requestId == null || reason == null || !REASONS.contains(reason) || !("sync".equals(path) || "stream".equals(path))
                || status < 400 || status > 599) throw new IllegalArgumentException("invalid clean refusal evidence");
        long n = sequence.incrementAndGet(); offered.increment();
        if (closing) { stopped.increment(); return false; }
        if (!queue.offer(new Evidence(1, boot, n, requestId, reason, path, status, true))) {
            overflow.increment(); return false;
        }
        return true;
    }

    private void drain() {
        while (!closing || !queue.isEmpty()) {
            try {
                Evidence e = queue.poll(100, TimeUnit.MILLISECONDS);
                if (e == null) continue;
                try { sink.accept(e); emitted.increment(); }
                catch (RuntimeException failure) { failed.increment(); }
            } catch (InterruptedException end) { break; }
        }
        int lost = queue.size(); queue.clear(); stopped.increment(lost);
    }

    @Override @jakarta.annotation.PreDestroy
    public void close() {
        Thread t;
        synchronized (this) { closing = true; t = worker; }
        if (t != null) {
            try { t.join(1000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (t.isAlive()) t.interrupt(); // never hold application shutdown indefinitely on a log sink
        } else { int lost = queue.size(); queue.clear(); stopped.increment(lost); }
    }
}
