package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.identity.TestBundles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Bounded journal I/O (JournalIoLimiter), bounded-journal round of 28 September 2026. The flush gate runs INSIDE a
 *  unit's permit, so holding it there is a unit stalled on storage; barriers, not sleeps, decide every ordering.
 *  Permit waits are uninterruptible by design, so a regression that leaks a permit would hang the test thread: the
 *  timeout runs each test on a separate thread and fails it instead of hanging the estate. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class JournalIoBoundTest {
    @TempDir Path root;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final UsageEventRepository repo = mock(UsageEventRepository.class);
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    /** Flush gate: while closed, every unit reaching it counts itself and waits (a stalled device). */
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger inside = new AtomicInteger(), maxInside = new AtomicInteger();
    /** While false the flush gate passes straight through (healthy storage). */
    private final AtomicBoolean stalling = new AtomicBoolean(true);
    private final CountDownLatch stall = new CountDownLatch(1);

    @AfterEach void stop() { release.countDown(); threads.shutdownNow(); }

    private UsageJournal open(int concurrency, int waiting) throws IOException {
        var journal = new UsageJournal(repo, meters, root.toString(), 1000, 100, 1000,
                new JournalEpochStore.Options(1024, 32, 60_000, 250, 268435456, 10, concurrency, waiting));
        journal.flushGate(base -> {
            if (!stalling.get()) return;
            maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
            try { if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timed out"); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
            finally { inside.decrementAndGet(); }
        });
        return journal;
    }
    private static UsageEvent event() {
        return new UsageEvent(null, null, null, UUID.randomUUID(), "model", "provider",
                10, 20, 30, new BigDecimal("0.123456"), false, "trace", 200, null, 42L,
                null, "UPSTREAM", UUID.randomUUID(), "OBSERVED");
    }
    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(5);
        }
    }
    private boolean onDisk(String identity) throws IOException {
        try (var paths = Files.walk(root, 2)) { return paths.anyMatch(p -> p.getFileName().toString().startsWith(identity)); }
    }
    private double refused(String reason) {
        var counter = meters.find("gateway.usage.journal.admission_refused").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test void activeUnitsNeverExceedTheConcurrencyAndTheRestWait() throws Exception {
        try (var journal = open(2, 100)) {
            var io = journal.ioLimiter();
            List<Future<?>> writers = new ArrayList<>();
            for (int i = 0; i < 6; i++) writers.add(threads.submit(() -> journal.append(event())));
            await(() -> inside.get() == 2 && io.queued() == 4, "two units stalled and four waiting");
            assertThat(io.active()).isEqualTo(2);
            assertThat(meters.get("gateway.usage.journal.io.active").gauge().value()).isEqualTo(2);
            assertThat(meters.get("gateway.usage.journal.io.queued").gauge().value()).isEqualTo(4);
            assertThat(meters.get("gateway.usage.journal.io.permits").gauge().value()).isEqualTo(2);
            release.countDown();
            for (var w : writers) w.get(10, TimeUnit.SECONDS);
            assertThat(maxInside.get()).isEqualTo(2);
            assertThat(journal.pending()).isEqualTo(6);
            assertThat(io.active()).isZero(); assertThat(io.queued()).isZero(); assertThat(io.available()).isEqualTo(2);
            assertThat(meters.get("gateway.usage.journal.io.duration").tag("op", "record").timer().count()).isEqualTo(6);
            assertThat(meters.get("gateway.usage.journal.io.duration").tag("op", "delete").timer()).isNotNull();
        }
    }

    /** The refusal boundary: a NEW identity once `waiting` units are queued, before anything exists; the settlement of
     *  an identity already held is never refused, is written once, and replays once. */
    @Test void saturationRefusesOnlyNewIdentitiesAndNeverASettlement() throws Exception {
        try (var journal = open(1, 2)) {
            var io = journal.ioLimiter();
            UUID request = UUID.randomUUID();
            release.countDown();   // the held request's intent is written while storage is healthy
            journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(request, null), "model", "provider");
            journal.flushGate(base -> {
                inside.incrementAndGet();
                try { if (!stall.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timed out"); }
                catch (InterruptedException e) { throw new IllegalStateException(e); }
            });
            List<UsageEvent> accepted = List.of(event(), event(), event());
            List<Future<?>> writers = new ArrayList<>();
            writers.add(threads.submit(() -> journal.append(accepted.get(0))));
            await(() -> inside.get() == 1, "one unit stalled on storage");
            writers.add(threads.submit(() -> journal.append(accepted.get(1))));
            writers.add(threads.submit(() -> journal.append(accepted.get(2))));
            await(() -> io.queued() == 2, "two admissions waiting");

            UsageEvent refusedRow = event();
            assertThatThrownBy(() -> journal.append(refusedRow))
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class)
                    .hasRootCauseMessage("Usage journal admission refused: io_saturated")
                    .matches(e -> ((UsageJournal.JournalUnavailableException) e).admissionRefused(), "admission refused");
            UUID refusedRequest = UUID.randomUUID();
            assertThatThrownBy(() -> journal.beginRequest(TestBundles.expiringAt(null),
                    new RequestIdentity(refusedRequest, null), "model", "provider"))
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class);
            assertThat(refused("io_saturated")).isEqualTo(2);
            assertThat(journal.pendingIdentities()).doesNotContain(refusedRow.getEventId().toString(), refusedRequest.toString());
            assertThat(onDisk(refusedRow.getEventId().toString())).isFalse();
            assertThat(onDisk(refusedRequest.toString())).isFalse();

            UsageEvent settlement = event();
            settlement.requestIdentity(request, null);
            Future<?> settling = threads.submit(() -> journal.append(settlement));
            await(() -> io.queued() == 3, "the settlement queued beyond the admission bound");
            assertThat(settling.isDone()).isFalse();

            stall.countDown();
            settling.get(10, TimeUnit.SECONDS);
            for (var w : writers) w.get(10, TimeUnit.SECONDS);
            assertThat(refused("io_saturated")).isEqualTo(2);
            assertThat(io.active()).isZero(); assertThat(io.queued()).isZero(); assertThat(io.available()).isEqualTo(1);
            assertThat(onDisk(request + ".intent")).as("the settlement replaced the request's intent").isFalse();
            journal.replay();
            verify(repo, times(1)).saveAndFlush(argThat(row -> row.getEventId().equals(request)));
            for (var row : accepted) verify(repo, times(1)).saveAndFlush(argThat(r -> r.getEventId().equals(row.getEventId())));
            verify(repo, times(4)).saveAndFlush(any());
            assertThat(journal.pending()).isZero();
        }
    }

    @Test void aLeaseClosedWithoutIoReturnsItsAdmissionPlace() throws Exception {
        try (var store = new JournalEpochStore(root, new JournalEpochStore.Options(1024, 32, 60_000, 250, 268435456, 10, 1, 1),
                100, meters)) {
            try (var lease = store.acquire("a", "a", true)) { assertThat(store.limiter.queued()).isEqualTo(1); }
            assertThat(store.limiter.queued()).isZero();
            store.gate = (point, path) -> { if (point.equals("afterResolve")) throw new IOException("injected"); };
            assertThatThrownBy(() -> store.acquire("b", "b", true)).hasMessage("injected");
            assertThat(store.limiter.queued()).isZero();
            store.gate = (point, path) -> { };
            try (var lease = store.acquire("c", "c", true)) {
                try (var permit = lease.io(JournalIoLimiter.Kind.RECORD)) {
                    assertThat(store.limiter.queued()).as("converted, not counted twice").isZero();
                    assertThat(store.limiter.active()).isEqualTo(1);
                }
            }
            assertThat(store.limiter.queued()).isZero(); assertThat(store.limiter.available()).isEqualTo(1);
        }
    }

    /**
     * Codex review F3 - the SCOPE of the I/O admission bound, pinned as it is. A new identity that needs an epoch to be
     * created waits for that creation BEFORE the admission point (tryReserveAdmission runs only once an open epoch
     * exists), so those waiters are not counted in {@code queued}: more than K+Q callers can wait at once. Their wait is
     * bounded in TIME (journal-epoch-create-wait-ms), not in number. Once the epoch exists, admission applies again.
     */
    @Test void callersWaitingForEpochCreationAreOutsideTheIoAdmissionCount() throws Exception {
        try (var store = new JournalEpochStore(root, new JournalEpochStore.Options(1024, 32, 60_000, 10_000, 268435456, 10, 1, 2),
                100, meters); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch creating = new CountDownLatch(1), created = new CountDownLatch(1);
            store.gate = (point, path) -> {
                if (point.equals("beforeRootFsync")) {
                    creating.countDown();
                    try { if (!created.await(10, TimeUnit.SECONDS)) throw new IOException("barrier timed out"); }
                    catch (InterruptedException e) { throw new IOException(e); }
                }
            };
            int callers = 1 + 2 + 5;   // K + Q + 5
            List<Future<String>> waiting = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                String id = "new-" + i;
                waiting.add(pool.submit(() -> {
                    try (var lease = store.acquire(id, id, true)) { return "admitted"; }
                    catch (IOException refused) { return refused.getMessage(); }
                }));
            }
            assertThat(creating.await(10, TimeUnit.SECONDS)).as("epoch creation started and is held").isTrue();
            Thread.sleep(300);
            assertThat(waiting).as("every caller waits for the creation").noneMatch(Future::isDone);
            assertThat(store.limiter.queued()).as("the waiters are NOT in the I/O admission count").isZero();
            assertThat(store.limiter.active()).isZero();
            assertThat(store.identityCount()).as("nothing admitted yet").isZero();
            created.countDown();
            for (var w : waiting) {
                assertThat(w.get(10, TimeUnit.SECONDS)).as("after creation each is admitted or refused at the bound")
                        .isIn("admitted", "Usage journal admission refused: io_saturated");
            }
            assertThat(store.limiter.queued()).isZero();
            assertThat(store.limiter.available()).isEqualTo(1);
        }
    }

    /** F3, the time bound and its cleanup: a creation that outlives journal-epoch-create-wait-ms refuses its waiters
     *  (epoch_create_timeout) without creating an identity or holding an admission place; the store recovers. */
    @Test void epochCreationWaitersTimeOutWithoutResidue() throws Exception {
        try (var store = new JournalEpochStore(root, new JournalEpochStore.Options(1024, 32, 60_000, 200, 268435456, 10, 1, 2),
                100, meters); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch creating = new CountDownLatch(1), created = new CountDownLatch(1);
            store.gate = (point, path) -> {
                if (point.equals("beforeRootFsync")) {
                    creating.countDown();
                    try { if (!created.await(10, TimeUnit.SECONDS)) throw new IOException("barrier timed out"); }
                    catch (InterruptedException e) { throw new IOException(e); }
                }
            };
            List<Future<String>> waiting = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                String id = "late-" + i;
                waiting.add(pool.submit(() -> {
                    try (var lease = store.acquire(id, id, true)) { return "admitted"; }
                    catch (IOException refused) { return refused.getMessage(); }
                }));
            }
            assertThat(creating.await(10, TimeUnit.SECONDS)).isTrue();
            for (var w : waiting) {
                assertThat(w.get(5, TimeUnit.SECONDS)).isEqualTo("Usage journal admission refused: epoch_create_timeout");
            }
            assertThat(store.limiter.queued()).as("no admission place held").isZero();
            assertThat(store.identityCount()).as("no identity created").isZero();
            created.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String after = "not attempted";
            while (System.nanoTime() < deadline) {
                try (var lease = store.acquire("after", "after", true)) { after = "admitted"; break; }
                catch (IOException retry) { after = retry.getMessage(); Thread.sleep(50); }
            }
            assertThat(after).as("the store recovers once the creation completes").isEqualTo("admitted");
        }
    }

    /** I/O failure after the rename and before the directory force: the record stays as recovery evidence and the
     *  permit is released exactly once (a double release would leave two permits for a bound of one). */
    @Test void aFailureAfterRenameKeepsTheRecordAndReleasesThePermitOnce() throws Exception {
        try (var journal = open(1, 4)) {
            release.countDown();
            var io = journal.ioLimiter();
            journal.epochGate((point, path) -> { if (point.equals("afterRename")) throw new IOException("injected after rename"); });
            UsageEvent row = event();
            assertThatThrownBy(() -> journal.append(row)).isInstanceOf(UsageJournal.JournalUnavailableException.class)
                    .matches(e -> !((UsageJournal.JournalUnavailableException) e).admissionRefused(),
                            "an I/O failure after rename is NOT an admission refusal: its record exists");
            assertThat(io.active()).isZero(); assertThat(io.queued()).isZero(); assertThat(io.available()).isEqualTo(1);
            assertThat(onDisk(row.getEventId() + ".json")).isTrue();
            assertThat(journal.pendingIdentities()).contains(row.getEventId().toString());
            journal.epochGate((point, path) -> { });
            journal.replay();
            verify(repo, times(1)).saveAndFlush(argThat(r -> r.getEventId().equals(row.getEventId())));
            assertThat(io.available()).isEqualTo(1);
        }
    }

    /** The permit is held from the open to the directory force: a unit between its rename and its directory force, or
     *  between an unlink and its directory force, can still mutate the journal and still counts against the bound. */
    @Test void thePermitCoversRenameAndUnlinkThroughTheirDirectoryForce() throws Exception {
        try (var journal = open(1, 4)) {
            stalling.set(false);
            var io = journal.ioLimiter();
            CountDownLatch at = new CountDownLatch(1), go = new CountDownLatch(1);
            AtomicBoolean pause = new AtomicBoolean(true);
            journal.epochGate((point, path) -> {
                if ((point.equals("afterRename") || point.equals("beforeUnlink")) && pause.get()) {
                    at.countDown();
                    try { if (!go.await(10, TimeUnit.SECONDS)) throw new IOException("barrier timed out"); }
                    catch (InterruptedException e) { throw new IOException(e); }
                }
            });
            UsageEvent row = event();
            Future<?> writer = threads.submit(() -> journal.append(row));
            assertThat(at.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(io.active()).as("renamed, directory not yet forced: still bounded").isEqualTo(1);
            Future<?> other = threads.submit(() -> journal.append(event()));
            await(() -> io.queued() == 1, "the next unit waiting");
            pause.set(false); go.countDown();
            writer.get(10, TimeUnit.SECONDS); other.get(10, TimeUnit.SECONDS);

            CountDownLatch unlinking = new CountDownLatch(1), proceed = new CountDownLatch(1);
            journal.epochGate((point, path) -> {
                if (point.equals("beforeUnlink")) {
                    unlinking.countDown();
                    try { if (!proceed.await(10, TimeUnit.SECONDS)) throw new IOException("barrier timed out"); }
                    catch (InterruptedException e) { throw new IOException(e); }
                }
            });
            Future<?> delivered = threads.submit(() -> journal.delivered(row.getEventId()));
            assertThat(unlinking.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(io.active()).as("an unlink and its directory force are one bounded unit").isEqualTo(1);
            proceed.countDown(); delivered.get(10, TimeUnit.SECONDS);
            assertThat(io.active()).isZero(); assertThat(io.available()).isEqualTo(1);
        }
    }

    /** Cancellation: an interrupt neither abandons the wait nor the write, and it is still there afterwards. */
    @Test void anInterruptedWaiterKeepsWaitingWritesOnceAndKeepsItsInterrupt() throws Exception {
        try (var journal = open(1, 4)) {
            var io = journal.ioLimiter();
            Future<?> blocker = threads.submit(() -> journal.append(event()));
            await(() -> inside.get() == 1, "the stalled unit");
            UsageEvent row = event();
            AtomicBoolean interruptKept = new AtomicBoolean();
            Thread waiter = Thread.ofVirtual().start(() -> {
                journal.append(row);
                interruptKept.set(Thread.currentThread().isInterrupted());
            });
            await(() -> io.queued() == 1, "the waiter queued");
            waiter.interrupt();
            waiter.join(200);
            assertThat(waiter.isAlive()).as("an interrupt does not end the wait").isTrue();
            assertThat(io.active()).isEqualTo(1);
            release.countDown();
            waiter.join(10_000); blocker.get(10, TimeUnit.SECONDS);
            assertThat(interruptKept).isTrue();
            assertThat(onDisk(row.getEventId() + ".json")).isTrue();
            assertThat(io.available()).isEqualTo(1);
        }
    }

    /** Waiters hold only their own identity's lease: the index lock stays free, replay skips a waiting identity instead
     *  of blocking on it, and maintenance (ungated) completes while every permit is held. */
    @Test void waitingHoldsNothingThatCompletionOrMaintenanceNeeds() throws Exception {
        try (var journal = open(1, 8)) {
            var io = journal.ioLimiter();
            UsageEvent held = event();
            stalling.set(false); journal.append(held); stalling.set(true);   // a record replay will list
            Future<?> blocker = threads.submit(() -> journal.append(event()));
            await(() -> inside.get() == 1, "the stalled unit");
            List<Future<?>> waiters = new ArrayList<>();
            waiters.add(threads.submit(() -> journal.append(held)));   // waits for a permit holding held's lease
            await(() -> io.queued() == 1, "the replacement waiting");
            for (int i = 0; i < 2; i++) waiters.add(threads.submit(() -> journal.append(event())));
            await(() -> io.queued() == 3, "three waiters");
            assertThat(threads.submit(() -> { journal.pending(); journal.pendingIdentities(); return true; })
                    .get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(threads.submit(() -> { journal.maintainEpochs(); return true; }).get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(threads.submit(() -> { journal.replay(); return true; }).get(2, TimeUnit.SECONDS))
                    .as("replay skips identities whose lease is held rather than waiting behind them").isTrue();
            verifyNoInteractions(repo);
            release.countDown();
            blocker.get(10, TimeUnit.SECONDS);
            for (var w : waiters) w.get(10, TimeUnit.SECONDS);
            journal.replay();
            verify(repo, times(4)).saveAndFlush(any());
            assertThat(journal.pending()).isZero();
        }
    }

    /** Replay's read is a bounded unit and its set-aside is a separate one: with ONE permit a nested acquisition would
     *  deadlock here, so completing proves units never nest. */
    @Test void replayAndQuarantineProgressWithOnePermit() throws Exception {
        try (var journal = open(1, 4)) {
            release.countDown();
            UsageEvent good = event(), bad = event();
            journal.append(good); journal.append(bad);
            Path corrupt;
            try (var paths = Files.walk(root, 2)) {
                corrupt = paths.filter(p -> p.getFileName().toString().equals(bad.getEventId() + ".json")).findFirst().orElseThrow();
            }
            Files.writeString(corrupt, "{truncated");
            assertThat(threads.submit(() -> { journal.replay(); return true; }).get(5, TimeUnit.SECONDS)).isTrue();
            verify(repo, times(1)).saveAndFlush(any());
            assertThat(meters.get("gateway.usage.journal.quarantine_records").gauge().value()).isEqualTo(1);
            assertThat(meters.get("gateway.usage.journal.io.duration").tag("op", "quarantine").timer().count()).isEqualTo(1);
            assertThat(meters.get("gateway.usage.journal.io.duration").tag("op", "replay_read").timer().count()).isEqualTo(2);
            assertThat(journal.ioLimiter().available()).isEqualTo(1);
        }
    }

    /** Shutdown: close while a unit holds a permit and another waits retains ownership (existing contract); both units
     *  still complete and their records are durable. New work is refused as before. */
    @Test void closeDuringAStalledUnitRetainsOwnershipAndTheAcceptedUnitsComplete() throws Exception {
        var journal = open(1, 4);
        var io = journal.ioLimiter();
        UUID request = UUID.randomUUID();
        var dispatchA = dispatch(request);
        var dispatchB = dispatch(request);
        UUID other = UUID.randomUUID();
        release.countDown();
        journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(request, null), "model", "provider");
        journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(other, null), "model", "provider");
        CountDownLatch stalled = new CountDownLatch(1);
        journal.flushGate(base -> {
            inside.incrementAndGet();
            try { if (!stalled.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timed out"); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
        });
        Future<?> first = threads.submit(() -> journal.beginDispatch(dispatchA));
        await(() -> inside.get() == 1, "the stalled dispatch record");
        journal.flushGate(base -> { });   // later units complete immediately once they hold the permit
        assertThat(io.available()).isZero();
        Future<?> second = threads.submit(() -> journal.beginDispatch(dispatch(other)));
        await(() -> io.queued() == 1, "a second unit waiting");
        assertThatThrownBy(journal::close).isInstanceOf(IOException.class).hasMessageContaining("ownership retained");
        stalled.countDown();
        first.get(10, TimeUnit.SECONDS); second.get(10, TimeUnit.SECONDS);
        assertThat(onDisk(request + "." + dispatchA.getDispatchId() + UsageJournal.DISPATCH_INTENT)).isTrue();
        assertThat(io.active()).isZero(); assertThat(io.available()).isEqualTo(1);
        assertThatThrownBy(() -> journal.beginDispatch(dispatchB)).isInstanceOf(UsageJournal.JournalUnavailableException.class);
        journal.close();
    }
    private static ProviderDispatch dispatch(UUID request) {
        return new ProviderDispatch(UUID.randomUUID(), request, 1, 1, 1, null, null, null, UUID.randomUUID(),
                "provider", "model", null, false, java.time.Instant.now(), null,
                ProviderDispatch.Outcome.UNKNOWN, null, null, null, null, null, "UNKNOWN");
    }

    @Test void boundsAreValidated() {
        assertThatThrownBy(() -> new JournalEpochStore.Options(1024, 32, 60_000, 250, 268435456, 10, 0, 64))
                .hasMessageContaining("journal-io-concurrency");
        assertThatThrownBy(() -> new JournalEpochStore.Options(1024, 32, 60_000, 250, 268435456, 10, 257, 64))
                .hasMessageContaining("journal-io-concurrency");
        assertThatThrownBy(() -> new JournalEpochStore.Options(1024, 32, 60_000, 250, 268435456, 10, 16, 0))
                .hasMessageContaining("journal-io-admission-waiting");
        assertThat(JournalEpochStore.Options.defaults().ioConcurrency()).isEqualTo(16);
        assertThat(JournalEpochStore.Options.defaults().ioAdmissionWaiting()).isEqualTo(64);
    }
}
