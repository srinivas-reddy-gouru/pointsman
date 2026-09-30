package dev.pointsman.gateway.streaming;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The threads a stream's settlement runs on, owned by the application lifecycle.
 *
 * <p>Settlement is accounting work already accepted: the budget reconcile, the concurrency release, the tallies and
 * the journal write of a request the gateway served. It runs here so that the client's disconnect cannot interrupt
 * it ({@link UninterruptibleSettlement}), and it must not be abandoned by a shutdown either.
 *
 * <p>ORDER AT SHUTDOWN. Spring stops lifecycle beans from the HIGHEST phase down. Boot's web server is two of them:
 * the graceful drain ({@link WebServerGracefulShutdownLifecycle#SMART_LIFECYCLE_PHASE}, MAX-1024) stops first and
 * waits for in-flight requests, then the server stop (MAX-2048) closes the connector, which is when a stream still
 * open is aborted and its {@code doFinally} settles. This bean therefore sits BELOW both, so it stops after the last
 * request the server could have finished or aborted has had its settlement submitted. The first version returned
 * {@code Integer.MAX_VALUE}, believing it stopped last; it stopped FIRST, before the drain, and every settlement of a
 * request that finished during the drain was rejected by a closed executor.
 *
 * <p>ACCEPTED WORK IS COUNTED, NOT INFERRED. Stopping after the server was necessary and not sufficient: the SIGTERM
 * drill of 18 September showed the executor finding nothing in flight the instant after the server stop, closing, and
 * the lower phases (the outbound HTTP resources, the Redis connection) shutting while twenty streams the stop had
 * just cut were still on their way to settle - they settled late against closed resources and kept their budget
 * reservations. So every request the controller accepts takes a {@link Ticket} on entry; a synchronous request
 * closes it on return, a provider stream hands it to its settlement, and {@link #stop()} waits - bounded - until
 * every ticket is closed, which is when the last accepted request has settled, however its client or the server
 * ended it.
 *
 * <p>Two things at the edges are handled explicitly rather than assumed away. A settlement submitted in the instant
 * between this bean's final check and its executor closing is not rejected: it runs on a fresh thread that nothing
 * interrupts, and is counted ({@link #lateSettlements()}). Work still open when the bounded wait
 * ({@code pointsman.streaming.settlement-shutdown-wait-ms}) expires is reported and counted
 * ({@link #abandonedAtShutdown()}); the report says what recovery can and cannot do for it: the request's intent is
 * on disk, and boot recovery turns it into ONE 503 {@code accounting_interrupted} row with UNKNOWN usage and zero
 * cost - it does not recover the final charge, and the budget reservation stays on the counter until its window
 * ends (UsageJournal.beginRequest, the recovery design).
 */
@Component
public class StreamSettlementExecutor implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(StreamSettlementExecutor.class);

    /** Below Boot's web-server stop (graceful drain - 1024 = MAX - 2048), so this stops after it; see the class note. */
    public static final int PHASE = WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE - 4096;

    private final ExecutorService threads = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("stream-settlement-", 0).factory());
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger outstanding = new AtomicInteger();
    private final AtomicInteger late = new AtomicInteger();
    private final AtomicInteger abandoned = new AtomicInteger();
    private final long shutdownWaitMillis;
    private volatile boolean running;

    public StreamSettlementExecutor(
            @Value("${pointsman.streaming.settlement-shutdown-wait-ms:30000}") long shutdownWaitMillis) {
        this.shutdownWaitMillis = shutdownWaitMillis;
    }

    /** Accepted work is exported (bounded-journal round, 28 Sep 2026): the fault experiment's in-flight count was read
     *  from the web server; this is the gateway's own count of what it accepted and has not yet settled. Optional so
     *  that the constructor callers in tests keep working. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meters) {
        meters.gauge("gateway.requests.accepted_outstanding", outstanding);
        meters.gauge("gateway.stream.settlements.in_flight", inFlight);
    }

    /** One accepted request, open until its settlement (or its synchronous return) closes it. */
    public final class Ticket implements AutoCloseable {
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile boolean handedToStream;

        /** The provider stream owns the ticket from here: its settlement closes it, not the controller's return. */
        public void handOffToStream() {
            handedToStream = true;
        }

        public boolean handedToStream() {
            return handedToStream;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) outstanding.decrementAndGet();
        }
    }

    /** Counts a request as accepted work until the returned ticket is closed. */
    public Ticket accept() {
        outstanding.incrementAndGet();
        return new Ticket();
    }

    /** Accepted requests not yet settled (sync ones still running, streams still open or settling). An observation
     *  (gauge gateway.requests.accepted_outstanding), not an admission cap: nothing is refused because of it. */
    public int outstanding() {
        return outstanding.get();
    }

    /** Runs the settlement and closes the request's ticket afterwards, whatever the settlement did. */
    public void settle(Ticket accepted, Runnable settlement) {
        try {
            settle(settlement);
        } finally {
            accepted.close();
        }
    }

    /**
     * Runs the settlement on an uninterruptible thread and waits for it; see {@link UninterruptibleSettlement}. Never
     * refuses: after closure the settlement still runs, on its own thread, and is counted as late.
     */
    public void settle(Runnable settlement) {
        inFlight.incrementAndGet();
        try {
            java.util.concurrent.Future<?> running;
            try {
                running = UninterruptibleSettlement.submit(threads, settlement);
            } catch (RejectedExecutionException closedMeanwhile) {
                // Only a refused SUBMISSION takes the fallback: nothing has run yet. A settlement that itself throws
                // this exception surfaces from await() below and propagates - it ran once, and is not rerun.
                late.incrementAndGet();
                log.warn("stream settlement submitted after the settlement executor closed; running it on its own thread"
                        + " (late settlements so far: {})", late.get());
                runOnOwnThread(settlement);
                return;
            }
            UninterruptibleSettlement.await(running);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    /** The late path: a fresh thread nobody interrupts, joined without letting the caller's interrupt cut it short. */
    private static void runOnOwnThread(Runnable settlement) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = Thread.ofVirtual().name("stream-settlement-late").start(() -> {
            try {
                settlement.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        Throwable t = failure.get();
        if (t instanceof RuntimeException runtime) throw runtime;
        if (t instanceof Error error) throw error;
        if (t != null) throw new IllegalStateException("stream settlement failed", t);
    }

    public int inFlight() {
        return inFlight.get();
    }

    /** Settlements that arrived after closure and ran on their own thread. */
    public int lateSettlements() {
        return late.get();
    }

    /** Accepted requests still open, or settlements still running, when the bounded shutdown wait expired. */
    public int abandonedAtShutdown() {
        return abandoned.get();
    }

    @Override
    public void start() {
        running = true;
    }

    /**
     * Waits for every accepted request to settle, bounded, then closes the threads to new work (running settlements
     * continue). Never abandons work silently, and never claims recovery preserves what it cannot.
     */
    @Override
    public void stop() {
        running = false;
        long deadline = System.currentTimeMillis() + shutdownWaitMillis;
        while ((outstanding.get() > 0 || inFlight.get() > 0) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        threads.shutdown();   // closes to NEW submissions; a settlement already running keeps its thread
        int left = inFlight.get();
        int open = outstanding.get();
        if (left > 0 || open > 0) {
            abandoned.addAndGet(Math.max(left, open));
            log.error("shutdown: {} accepted request(s) still open and {} settlement(s) still running after {} ms."
                    + " Their intents are on disk: boot recovery records each as a 503 accounting_interrupted row with"
                    + " UNKNOWN usage and zero cost; the final charge is NOT recovered and the budget reservation stays"
                    + " on the counter until its window ends.", open, left, shutdownWaitMillis);
        } else {
            log.info("shutdown: every accepted request settled and every stream settlement in flight completed"
                    + " (late settlements: {})", late.get());
        }
        try {
            threads.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** After Boot's web-server drain and stop: nothing that can still submit a settlement outranks this. */
    @Override
    public int getPhase() {
        return PHASE;
    }
}
