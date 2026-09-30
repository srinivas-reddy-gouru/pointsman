package dev.pointsman.gateway.tenancy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/** Bounds journal filesystem work (bounded-journal round, 28 Sep 2026; design in the round's DESIGN.md).
 *
 * <p>Under a 50 ms storage delay the l7h4-1 fault experiment showed about 150 journal units blocked in force, rename and
 * unlink at once, each on its own virtual thread: every blocked unit held a descriptor and made the JDK add a
 * compensating carrier, and nothing stopped new requests joining. Now at most {@code concurrency} units run; the rest
 * park on a FAIR semaphore (a parked virtual thread holds no carrier and opens nothing) and are served in arrival
 * order, so replay is never starved.
 *
 * <p>Only a NEW identity can be refused, and only at the store's admission point, before anything is created: it
 * reserves a place in the queue ({@link #tryReserveAdmission}) and is refused once {@code admissionWaiting} units are
 * queued. Every other unit (settlements, dispatch records, deletes, replay) joins the queue unconditionally and waits:
 * the provider was already dispatched, so it is never refused. A permit is acquired uninterruptibly, never times out,
 * and is released exactly once, after its unit has returned or thrown - never while the unit can still mutate the
 * journal. Lock order: identity lease, then permit; a permit holder never waits for a lease, an epoch or a second
 * permit.
 *
 * <p><b>Scope (review finding F3, 28 Sep).</b> This bounds journal filesystem UNITS, not requests. {@code queued}
 * counts reserved admissions and units waiting for a permit; a new identity still waiting for its epoch to be created
 * has not reached {@link #tryReserveAdmission} and is not counted (bounded by the store's creation wait, not in
 * number), and units of already-admitted identities join unconditionally, so {@code queued} can exceed
 * {@code admissionWaiting}. Concurrent HTTP request lifecycles are bounded separately at ingress
 * ({@code pointsman.intake.max-in-flight}); settlement work that outlives a client timeout or disconnect is not. The
 * bound keeps at most {@code concurrency} journal units blocked in the kernel; it does not bound the JDK carrier pool,
 * which other blocking work also grows and which retains compensating carriers after a burst. */
final class JournalIoLimiter {
    enum Kind { RECORD, DELETE, MOVE, QUARANTINE, REPLAY_READ }

    private final int concurrency;
    private final int admissionWaiting;
    private final Semaphore permits;
    /** Units not yet holding a permit: waiters plus admission reservations not yet converted. */
    private final AtomicInteger queued = new AtomicInteger();
    private final AtomicInteger active = new AtomicInteger();
    private final Timer waits;
    private final Map<Kind, Timer> durations = new EnumMap<>(Kind.class);

    JournalIoLimiter(int concurrency, int admissionWaiting, MeterRegistry meters) {
        this.concurrency = concurrency;
        this.admissionWaiting = admissionWaiting;
        this.permits = new Semaphore(concurrency, true);
        meters.gauge("gateway.usage.journal.io.permits", this, l -> l.concurrency);
        meters.gauge("gateway.usage.journal.io.active", active);
        meters.gauge("gateway.usage.journal.io.queued", queued);
        waits = Timer.builder("gateway.usage.journal.io.wait")
                .description("Time a journal filesystem unit waited for an I/O permit").register(meters);
        for (Kind kind : Kind.values()) durations.put(kind, Timer.builder("gateway.usage.journal.io.duration")
                .description("Journal filesystem unit duration while holding an I/O permit")
                .tag("op", kind.name().toLowerCase(Locale.ROOT)).register(meters));
    }

    /** Admission of a new identity: takes a queue place only while fewer than {@code admissionWaiting} are queued. */
    boolean tryReserveAdmission() {
        for (;;) {
            int current = queued.get();
            if (current >= admissionWaiting) return false;
            if (queued.compareAndSet(current, current + 1)) return true;
        }
    }

    /** An admission reservation that will never be converted (the lease closed without I/O). */
    void cancelReservation() { queued.decrementAndGet(); }

    /** Waits, uninterruptibly and without a deadline, for a permit. {@code reserved}: the caller already holds a queue
     *  place from {@link #tryReserveAdmission}. The caller's interrupt status is preserved. */
    Permit acquire(Kind kind, boolean reserved) {
        if (!reserved) queued.incrementAndGet();
        long start = System.nanoTime();
        permits.acquireUninterruptibly();
        queued.decrementAndGet();
        active.incrementAndGet();
        long acquired = System.nanoTime();
        waits.record(acquired - start, java.util.concurrent.TimeUnit.NANOSECONDS);
        return new Permit(kind, acquired);
    }

    int active() { return active.get(); }
    int queued() { return queued.get(); }
    int available() { return permits.availablePermits(); }
    int concurrency() { return concurrency; }
    int admissionWaiting() { return admissionWaiting; }

    /** One unit's permit. Closed in a finally after the unit returned or threw; a second close is a no-op. */
    final class Permit implements AutoCloseable {
        private final Kind kind;
        private final long acquired;
        private boolean released;
        private Permit(Kind kind, long acquired) { this.kind = kind; this.acquired = acquired; }
        @Override public void close() {
            if (released) return;
            released = true;
            durations.get(kind).record(System.nanoTime() - acquired, java.util.concurrent.TimeUnit.NANOSECONDS);
            active.decrementAndGet();
            permits.release();
        }
    }
}
