package dev.pointsman.gateway.streaming;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The threads a stream's settlement runs on, owned by the application lifecycle.
 *
 * <p>Settlement is accounting work already accepted: the budget reconcile, the concurrency release, the tallies and
 * the journal write of a request the gateway served. It runs here so that the client's disconnect cannot interrupt
 * it ({@link UninterruptibleSettlement}), and it must not be abandoned by a shutdown either. This bean stops in the
 * last lifecycle phase, after the web server has stopped accepting requests, and waits - bounded by
 * {@code pointsman.streaming.settlement-shutdown-wait-ms} - for every settlement in flight to finish before the
 * context closes. A settlement still running when the bound expires is reported; its request's intent record is
 * still on disk, so boot recovery settles it as interrupted rather than losing it.
 */
@Component
public class StreamSettlementExecutor implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(StreamSettlementExecutor.class);

    private final ExecutorService threads = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("stream-settlement-", 0).factory());
    private final AtomicInteger inFlight = new AtomicInteger();
    private final long shutdownWaitMillis;
    private volatile boolean running;

    public StreamSettlementExecutor(
            @Value("${pointsman.streaming.settlement-shutdown-wait-ms:30000}") long shutdownWaitMillis) {
        this.shutdownWaitMillis = shutdownWaitMillis;
    }

    /** Runs the settlement on an uninterruptible thread and waits for it; see {@link UninterruptibleSettlement}. */
    public void settle(Runnable settlement) {
        inFlight.incrementAndGet();
        try {
            UninterruptibleSettlement.run(threads, settlement);
        } finally {
            inFlight.decrementAndGet();
        }
    }

    public int inFlight() {
        return inFlight.get();
    }

    @Override
    public void start() {
        running = true;
    }

    /** Waits for accepted settlements, bounded, then closes the threads. Never abandons work silently. */
    @Override
    public void stop() {
        running = false;
        long deadline = System.currentTimeMillis() + shutdownWaitMillis;
        while (inFlight.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int left = inFlight.get();
        if (left > 0) {
            log.error("shutdown: {} stream settlement(s) still running after {} ms; their intents remain on disk and "
                    + "boot recovery settles them as interrupted", left, shutdownWaitMillis);
        } else {
            log.info("shutdown: every stream settlement in flight completed");
        }
        threads.shutdown();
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

    /** Last phase: after the web server (which stops accepting requests first) and the request path's beans. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
