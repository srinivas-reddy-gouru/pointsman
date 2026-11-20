package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * FAST-REFUSAL v6 (12 Nov 2026): THE MANIFEST'S PREPARE WRITE HAS A DEADLINE, COUNTED FROM THE REQUEST'S ARRIVAL.
 *
 * <p>PREPARE is one transaction inserting the request's PREPARED reservation rows before the counter reserve runs. The
 * connection pool's timeout bounds only the wait for a connection; a commit that the database cannot make durable (its
 * disk halted) waits as long as the disk does. Stage 159 (12 Nov) traced its 12 budget refusals over 3 s to exactly that:
 * 97 % of their time inside PREPARE, then a refusal the moment it returned.
 *
 * <p>Here PREPARE runs on its own virtual thread and the request waits for it until {@code arrival + deadline}, arrival
 * being {@code RequestCorrelationFilter.REQUEST_START_NANOS}, the first filter's monotonic stamp. Past the deadline the
 * request gives up through one compare-and-set on a three-state phase (PENDING, DONE, ABANDONED) and throws
 * {@link PrepareDeadlineException}; the engine turns that into the UNRECORDED verdict exactly as for any failed PREPARE
 * (503 accounting_unavailable, manifest_unrecorded), before the reserve script and before any dispatch.
 *
 * <p>WHY A TIMED-OUT REQUEST CANNOT RESUME, DISPATCH OR CHARGE: the write thread can only run {@code prepare} and, if it
 * loses the race, mark its own rows REFUSED. Reserving on the counter, dispatching and settling all happen on the request
 * thread after PREPARE returns, and the request thread has already left with the refusal. The phase decides once: a
 * write that finished first returns its ids to a request that proceeds normally; a request that gave up first leaves
 * the write's rows to be refused. Never both.
 */
public final class ManifestPrepareDeadline {

    public static final String METER = "pointsman.budget.manifest.prepare_deadline";

    static final int PENDING = 0, DONE = 1, ABANDONED = 2;
    private static final Logger log = LoggerFactory.getLogger(ManifestPrepareDeadline.class);
    private static final dev.pointsman.gateway.observability.RateLimitedLog LATE_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);
    private static final Executor WRITES =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("manifest-prepare-", 0).factory());

    private final MeterRegistry meters;
    private final long deadlineMillis;
    private final LongSupplier clock;
    private final Executor executor;
    private final long retryPauseMillis;

    public ManifestPrepareDeadline(MeterRegistry meters, long deadlineMillis) {
        this(meters, deadlineMillis, System::nanoTime, WRITES, 1_000);
    }

    ManifestPrepareDeadline(MeterRegistry meters, long deadlineMillis, LongSupplier clock, Executor executor, long retryPauseMillis) {
        if (deadlineMillis <= 0) {
            throw new IllegalArgumentException("a prepare deadline must be positive (0 means no deadline object at all)");
        }
        this.meters = meters;
        this.deadlineMillis = deadlineMillis;
        this.clock = clock;
        this.executor = executor;
        this.retryPauseMillis = retryPauseMillis;
    }

    /**
     * PREPARE, waited for until {@code arrivalNanos + deadline}. Returns the row ids when the write finished in time (or
     * in the instant the request was giving up: the phase decided for the write). Throws the write's own exception when
     * it failed in time, and {@link PrepareDeadlineException} when the request gave up; nothing is reserved either way.
     */
    public List<UUID> prepare(ReservationManifest m, UUID requestId, String tag, List<ReservationManifest.Entry> entries,
                              long arrivalNanos) {
        long remaining = TimeUnit.MILLISECONDS.toNanos(deadlineMillis) - (clock.getAsLong() - arrivalNanos);
        if (remaining <= 0) {
            meters.counter(METER, "outcome", "expired_before_prepare").increment();
            throw new PrepareDeadlineException("the request reached its reservation " + deadlineMillis
                    + " ms after arriving; nothing was written or reserved");
        }
        long generation = entries.isEmpty() ? 0L : entries.get(0).generation();
        AtomicInteger phase = new AtomicInteger(PENDING);
        CompletableFuture<List<UUID>> write = CompletableFuture.supplyAsync(() -> {
            List<UUID> ids = m.prepare(requestId, tag, entries);
            if (!phase.compareAndSet(PENDING, DONE)) {
                refuseLateRows(m, ids, generation, requestId);
            }
            return ids;
        }, executor);
        try {
            return write.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            if (phase.compareAndSet(PENDING, ABANDONED)) {
                meters.counter(METER, "outcome", "refused").increment();
                throw new PrepareDeadlineException("the reservation rows were not durable within " + deadlineMillis
                        + " ms of the request's arrival; nothing was reserved");
            }
            meters.counter(METER, "outcome", "finished_at_the_deadline").increment();
            return write.join();
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException(cause);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (phase.compareAndSet(PENDING, ABANDONED)) {
                meters.counter(METER, "outcome", "refused").increment();
                throw new PrepareDeadlineException("the request thread was interrupted while its reservation rows were"
                        + " being written; nothing was reserved");
            }
            return write.join();
        }
    }

    /** The request left before its rows were durable: they are terminal REFUSED, which is what the request did. */
    private void refuseLateRows(ReservationManifest m, List<UUID> ids, long generation, UUID requestId) {
        for (int attempt = 1; ; attempt++) {
            try {
                m.transition(ids, ReservationManifest.Transition.REFUSED, generation);
                meters.counter(METER, "outcome", "late_rows_refused").increment();
                return;
            } catch (RuntimeException e) {
                if (attempt >= 2) {
                    meters.counter(METER, "outcome", "late_rows_left_prepared").increment();
                    String suffix = LATE_LOG.allow("late");
                    if (suffix != null) {
                        log.warn("the PREPARED rows of request {}, refused at its prepare deadline, could not be marked"
                                + " REFUSED ({}: {}); nothing was reserved for them, and they stay PREPARED for the recovery"
                                + " procedure{}", requestId, e.getClass().getName(), e.getMessage(), suffix);
                    }
                    return;
                }
                try {
                    Thread.sleep(retryPauseMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public long deadlineMillis() {
        return deadlineMillis;
    }

    /** The request gave up on its PREPARE at the deadline: nothing was reserved. */
    public static final class PrepareDeadlineException extends RuntimeException {
        public PrepareDeadlineException(String message) {
            super(message);
        }
    }
}
