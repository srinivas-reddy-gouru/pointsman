package dev.pointsman.gateway.tenancy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Test-only: holds a real journal bean at its I/O bound (bounded-journal round, 28 Sep 2026). Every permit is held by a
 *  unit stalled in the flush gate and every admission place is taken, so the next NEW identity is refused io_saturated.
 *  Closing releases the stall and waits until every held unit has completed and nothing is queued. */
public final class JournalSaturation implements AutoCloseable {
    private final UsageJournal journal;
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<Thread> holders = new ArrayList<>();
    private final java.util.concurrent.atomic.AtomicReference<RuntimeException> writerFailure = new java.util.concurrent.atomic.AtomicReference<>();
    /** Admission places held WITHOUT a unit behind them (follow-up 3): freeing them makes places available while every
     *  filesystem permit stays stalled in the flush gate - the barrier the refusal-path tests need. Several, reserved
     *  BEFORE the stalled units, so a delivery or replay unit that joins the queue meanwhile cannot take the only one. */
    static final int HELD_PLACES = 8;
    private final java.util.concurrent.atomic.AtomicInteger placesHeld = new java.util.concurrent.atomic.AtomicInteger();

    private JournalSaturation(UsageJournal journal) { this.journal = journal; }

    public static JournalSaturation saturate(UsageJournal journal) throws InterruptedException {
        return saturate(journal, false);
    }

    /** As {@link #saturate}, but {@value #HELD_PLACES} of the Q admission places are bare reservations that
     *  {@link #freeHeldPlace()} releases on demand; the K permits stay stalled until {@link #close()}. */
    public static JournalSaturation saturateHoldingOnePlace(UsageJournal journal) throws InterruptedException {
        return saturate(journal, true);
    }

    /** Frees every held admission place (idempotent). Safe to call from a journal gate callback. */
    public void freeHeldPlace() {
        for (int n = placesHeld.getAndSet(0); n > 0; n--) journal.ioLimiter().cancelReservation();
    }

    private static JournalSaturation saturate(UsageJournal journal, boolean holdOnePlace) throws InterruptedException {
        var s = new JournalSaturation(journal);
        var io = journal.ioLimiter();
        // Active I/O can include a replay read that will return even while our flush gate is held. Waiting only
        // for active==K can falsely declare saturation, then let a new admission into the filesystem queue.
        var allPermitsAtFlush = new CountDownLatch(io.concurrency());
        if (holdOnePlace) {   // first, while places are certainly free
            for (int i = 0; i < HELD_PLACES; i++) {
                if (!io.tryReserveAdmission()) { s.freeHeldPlace(); throw new IllegalStateException("could not hold places"); }
                s.placesHeld.incrementAndGet();
            }
        }
        journal.flushGate(base -> {
            allPermitsAtFlush.countDown();
            try { if (!s.release.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("saturation barrier timed out"); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
        });
        int units = io.concurrency() + io.admissionWaiting() - (holdOnePlace ? HELD_PLACES : 0);
        var decided = new CountDownLatch(units);
        var seen = java.util.concurrent.ConcurrentHashMap.<Thread>newKeySet();
        String prefix = "saturation-" + UUID.randomUUID() + "-";
        journal.epochGate((point, path) -> {
            Thread thread = Thread.currentThread();
            if (thread.getName().startsWith(prefix) && (point.equals("afterResolve") || point.equals("admissionRefused"))
                    && seen.add(thread)) decided.countDown();
        });
        for (int i = 0; i < units; i++) s.holders.add(Thread.ofVirtual().name(prefix + i).start(() -> {
            try { journal.append(new UsageEvent(
                null, null, null, UUID.randomUUID(), "saturation", "saturation", 0, 0, 0, BigDecimal.ZERO, false, null,
                200, null, 0L, null, "UPSTREAM", UUID.randomUUID(), "OBSERVED")); }
            catch (RuntimeException failure) {
                // Existing replay/leader work may occupy a queue place first. A surplus fixture admission may
                // refuse, but it MUST finish before the caller installs its first-refusal trigger.
                if (!UsageJournal.isAdmissionRefusal(failure)) s.writerFailure.compareAndSet(null, failure);
            } finally { if (seen.add(Thread.currentThread())) decided.countDown(); }
        }));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (decided.getCount() > 0 || io.admissionWaiters() > 0 || allPermitsAtFlush.getCount() > 0
                || io.active() < io.concurrency() || io.queued() < io.admissionWaiting()) {
            if (System.nanoTime() > deadline) { s.close(); throw new IllegalStateException("journal did not saturate"); }
            Thread.sleep(5);
        }
        journal.epochGate((point, path) -> { });
        if (s.writerFailure.get() != null) { s.close(); throw s.writerFailure.get(); }
        return s;
    }

    @Override public void close() throws InterruptedException {
        freeHeldPlace();
        journal.flushGate(base -> { });
        release.countDown();
        for (Thread t : holders) t.join(TimeUnit.SECONDS.toMillis(30));
        var io = journal.ioLimiter();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (io.active() > 0 || io.queued() > 0) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("journal did not drain its I/O queue");
            Thread.sleep(5);
        }
        if (writerFailure.get() != null) throw writerFailure.get();
    }
}
