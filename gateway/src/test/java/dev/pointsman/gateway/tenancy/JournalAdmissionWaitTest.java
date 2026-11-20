package dev.pointsman.gateway.tenancy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import static org.assertj.core.api.Assertions.*;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class JournalAdmissionWaitTest {
    @TempDir Path root;

    private JournalEpochStore store(long waitMs, int waiters) throws IOException {
        return new JournalEpochStore(root, new JournalEpochStore.Options(1024, 32, 60000, 1000,
                268435456, 10, 1, 1, waitMs, waiters), 100, new SimpleMeterRegistry());
    }
    private static void await(BooleanSupplier condition) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= until) throw new AssertionError("condition not reached");
            Thread.sleep(2);
        }
    }
    private static String acquire(JournalEpochStore store, String id) throws IOException {
        try (var lease = store.acquire(id, id, true)) { return "admitted"; }
        catch (JournalEpochStore.AdmissionRefused refusal) { return refusal.reason; }
    }

    @Test void waitingAdmissionOwnsNothingAndSucceedsAfterHeadroomReturns() throws Exception {
        try (var store = store(2000, 2)) {
            var blocker = store.acquire("held", "held", true);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    var next = pool.submit(() -> acquire(store, "next"));
                    await(() -> store.limiter.admissionWaiters() == 1);
                    assertThat(store.identityCount()).isEqualTo(1); // Also proves waiting holds no index lock.
                    assertThat(store.pendingIdentities()).containsExactly("held");
                    assertThat(store.limiter.queued()).isEqualTo(1);
                    assertThat(store.limiter.active()).isZero();
                    blocker.close();
                    assertThat(next.get(5, TimeUnit.SECONDS)).isEqualTo("admitted");
                    assertThat(store.identityCount()).isZero();
                    assertThat(store.limiter.admissionWaiters()).isZero();
                    assertThat(store.limiter.queued()).isZero();
                } finally { blocker.close(); pool.shutdownNow(); }
            }
        }
    }

    @Test void expiryLeavesNoIdentityOrReservation() throws Exception {
        try (var store = store(120, 2); var blocker = store.acquire("held", "held", true)) {
            long start = System.nanoTime();
            assertThat(acquire(store, "expired")).isEqualTo("admission_wait_timeout");
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(80L, 2000L);
            assertThat(store.pendingIdentities()).containsExactly("held");
            assertThat(store.limiter.admissionWaiters()).isZero();
            assertThat(store.limiter.queued()).isEqualTo(1);
        }
    }

    @Test void waiterCapacityIsSeparateFromIoQueueAndRefusesWithoutAllocation() throws Exception {
        try (var store = store(5000, 1); var blocker = store.acquire("held", "held", true);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = pool.submit(() -> acquire(store, "first"));
                await(() -> store.limiter.admissionWaiters() == 1);
                assertThat(acquire(store, "excess")).isEqualTo("admission_wait_full");
                assertThat(store.pendingIdentities()).containsExactly("held");
                blocker.close();
                assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("admitted");
            } finally { pool.shutdownNow(); }
        }
    }

    @Test void interruptedWaitReturnsItsSlotAndRestoresInterrupt() throws Exception {
        try (var store = store(5000, 1); var blocker = store.acquire("held", "held", true)) {
            var result = new CompletableFuture<String>();
            var interrupted = new AtomicBoolean();
            Thread thread = Thread.startVirtualThread(() -> {
                try { result.complete(acquire(store, "cancelled")); }
                catch (Throwable t) { result.completeExceptionally(t); }
                finally { interrupted.set(Thread.currentThread().isInterrupted()); }
            });
            try {
                await(() -> store.limiter.admissionWaiters() == 1);
                thread.interrupt(); thread.join(3000);
                assertThat(result.get(1, TimeUnit.SECONDS)).isEqualTo("admission_cancelled");
                assertThat(interrupted.get()).isTrue();
                assertThat(store.limiter.admissionWaiters()).isZero();
                assertThat(store.pendingIdentities()).containsExactly("held");
                assertThat(store.limiter.queued()).isEqualTo(1);
            } finally { thread.interrupt(); }
        }
    }

    @Test void alreadyInterruptedNewAdmissionDoesNotAllocate() throws Exception {
        try (var store = store(2000, 1)) {
            Thread.currentThread().interrupt();
            try {
                assertThat(acquire(store, "cancelled")).isEqualTo("admission_cancelled");
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                assertThat(store.identityCount()).isZero();
            } finally { Thread.interrupted(); }
        }
    }

    @Test void closingWakesWaitersWithoutReleasingExistingObligations() throws Exception {
        try (var store = store(5000, 2); var blocker = store.acquire("held", "held", true);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var waiting = pool.submit(() -> acquire(store, "closing"));
                await(() -> store.limiter.admissionWaiters() == 1);
                assertThatThrownBy(store::close).isInstanceOf(IOException.class).hasMessageContaining("operations still active");
                assertThat(waiting.get(2, TimeUnit.SECONDS)).isEqualTo("admission_closed");
                assertThat(store.limiter.queued()).isEqualTo(1);
                assertThat(store.limiter.admissionWaiters()).isZero();
            } finally { pool.shutdownNow(); }
        }
    }

    @Test void existingIdentityStillProgressesWhileNewAdmissionsWait() throws Exception {
        try (var store = store(5000, 2); var blocker = store.acquire("held", "held", true);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var waiting = pool.submit(() -> acquire(store, "new"));
                await(() -> store.limiter.admissionWaiters() == 1);
                try (var existing = store.acquire("held", "held", true);
                     var permit = existing.io(JournalIoLimiter.Kind.DELETE)) {
                    assertThat(store.limiter.active()).isEqualTo(1);
                    assertThat(store.identityCount()).isEqualTo(1);
                }
                blocker.close();
                assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("admitted");
            } finally { pool.shutdownNow(); }
        }
    }

    @Test void failureAtWaitBoundaryUnregisters() throws Exception {
        try (var store = store(2000, 1); var blocker = store.acquire("held", "held", true)) {
            store.gate = (point, path) -> { if (point.equals("beforeAdmissionWait")) throw new IOException("injected"); };
            assertThatThrownBy(() -> store.acquire("new", "new", true)).hasMessage("injected");
            assertThat(store.limiter.admissionWaiters()).isZero();
            assertThat(store.pendingIdentities()).containsExactly("held");
            assertThat(store.limiter.queued()).isEqualTo(1);
        }
    }

    @Test void zeroWaitRetainsImmediateRefusal() throws Exception {
        try (var store = store(0, 1); var blocker = store.acquire("held", "held", true)) {
            assertThat(acquire(store, "new")).isEqualTo("io_saturated");
            assertThat(store.limiter.admissionWaiters()).isZero();
        }
    }

    @Test void identityCreatedWhileWaitingIsReusedWithoutAnotherReservation() throws Exception {
        try (var store = store(5000, 2); var blocker = store.acquire("held", "held", true);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var reached = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            store.gate = (point, path) -> {
                if (point.equals("beforeAdmissionWait")) {
                    reached.countDown();
                    try { if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("barrier timeout"); }
                    catch (InterruptedException e) { throw new IOException(e); }
                }
            };
            try {
                var waiting = pool.submit(() -> acquire(store, "shared"));
                assertThat(reached.await(5, TimeUnit.SECONDS)).isTrue();
                // A legacy attempt can acquire an identity through its existing capacity holder.
                try (var other = store.acquire("shared", "held", true)) {
                    var path = other.directory().resolve("shared.intent");
                    java.nio.file.Files.writeString(path, "retained");
                    other.present("shared.intent", path);
                }
                blocker.close(); resume.countDown();
                assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("admitted");
                assertThat(store.pendingIdentities()).containsExactly("shared");
                assertThat(store.limiter.queued()).isZero();
                assertThat(store.limiter.admissionWaiters()).isZero();
            } finally { resume.countDown(); pool.shutdownNow(); }
        }
    }

    @Test void capacityIsRecheckedAfterWaitWithoutLeakingTicket() throws Exception {
        try (var store = new JournalEpochStore(root, new JournalEpochStore.Options(1024,32,60000,1000,
                     268435456,10,1,1,5000,2), 2, new SimpleMeterRegistry());
             var blocker = store.acquire("held", "held", true);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var reached = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            store.gate = (point, path) -> {
                if (point.equals("beforeAdmissionWait")) {
                    reached.countDown();
                    try { if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("barrier timeout"); }
                    catch (InterruptedException e) { throw new IOException(e); }
                }
            };
            try {
                var waiting = pool.submit(() -> acquire(store, "new"));
                assertThat(reached.await(5, TimeUnit.SECONDS)).isTrue();
                try (var child = store.acquire("child", "held", true)) {
                    var path = child.directory().resolve("child.intent");
                    java.nio.file.Files.writeString(path, "retained"); child.present("child.intent", path);
                }
                // Convert the reservation but retain the original identity, filling the capacity.
                try (var permit = blocker.io(JournalIoLimiter.Kind.RECORD)) { }
                resume.countDown();
                assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("capacity");
                assertThat(store.identityCount()).isEqualTo(2);
                assertThat(store.limiter.queued()).isZero();
                assertThat(store.limiter.admissionWaiters()).isZero();
            } finally { resume.countDown(); pool.shutdownNow(); }
        }
    }

    @Test void fifoHeadCannotBeBypassedAndCancelledHeadWakesSuccessor() throws Exception {
        var io = new JournalIoLimiter(1, 1, new SimpleMeterRegistry());
        assertThat(io.tryReserveAdmission()).isTrue();
        try (var first = io.registerAdmissionWaiter(2); var second = io.registerAdmissionWaiter(2)) {
            assertThat(io.registerAdmissionWaiter(2)).isNull();
            io.cancelReservation();
            assertThat(io.tryReserveAdmission()).isFalse();
            assertThat(io.tryReserveAdmission(second)).isFalse();
            assertThat(first.await(System.nanoTime() + TimeUnit.SECONDS.toNanos(1))).isEqualTo(JournalIoLimiter.AdmissionReady.READY);
            first.close();
            assertThat(second.await(System.nanoTime() + TimeUnit.SECONDS.toNanos(1))).isEqualTo(JournalIoLimiter.AdmissionReady.READY);
            assertThat(io.tryReserveAdmission(second)).isTrue();
            assertThat(io.admissionWaiters()).isZero();
            io.cancelReservation();
        }
        assertThat(io.queued()).isZero();
    }

    @Test void expiredDeadlineCannotBeRestartedByNotifications() throws Exception {
        var io = new JournalIoLimiter(1, 1, new SimpleMeterRegistry());
        try (var waiter = io.registerAdmissionWaiter(1)) {
            assertThat(waiter.await(System.nanoTime() - 1)).isEqualTo(JournalIoLimiter.AdmissionReady.TIMED_OUT);
            assertThat(io.queued()).isZero();
        }
        assertThat(io.admissionWaiters()).isZero();
    }

    @Test void validatesBoundsAndPreservesDefault() {
        assertThat(JournalEpochStore.Options.defaults().admissionWaitMs()).isZero();
        assertThatThrownBy(() -> new JournalEpochStore.Options(1024,32,60000,250,268435456,10,16,32,-1,64))
                .hasMessageContaining("journal-admission-wait-ms");
        assertThatThrownBy(() -> new JournalEpochStore.Options(1024,32,60000,250,268435456,10,16,32,30001,64))
                .hasMessageContaining("journal-admission-wait-ms");
        assertThatThrownBy(() -> new JournalEpochStore.Options(1024,32,60000,250,268435456,10,16,32,2000,0))
                .hasMessageContaining("journal-admission-max-waiters");
    }
}
