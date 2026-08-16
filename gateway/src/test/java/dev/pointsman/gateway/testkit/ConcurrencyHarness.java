package dev.pointsman.gateway.testkit;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

/**
 * Phase-1 CONCURRENCY-axis tooling — a deterministic <b>barrier-release-join</b> harness, no sleeps. N
 * tasks each block on a {@link CyclicBarrier}, are released in the same instant (maximal contention on the
 * shared state under test), then joined; every result or exception is captured. This is how a reserve-race,
 * a double-refund interleaving, or an invalidation-under-load resurrection becomes a repeatable test instead
 * of a {@code Thread.sleep} flake — the suite has 13 sleep-based concurrency tests and 1 barrier one today,
 * which is exactly why its one real-thread test flaked (why-the-tests-missed-these §4.2).
 */
public final class ConcurrencyHarness {

    private ConcurrencyHarness() { }

    /** The outcome of a race: successful results and per-task failures (the cause, not the wrapper). */
    public record Results<T>(List<T> results, List<Throwable> failures) {
        public int successCount() {
            return results.size();
        }

        public int failureCount() {
            return failures.size();
        }
    }

    /**
     * Launch {@code n} tasks that all block on a barrier, release simultaneously, run {@code task}, and
     * join. Deterministic contention: the barrier guarantees no task starts until all {@code n} are ready.
     */
    public static <T> Results<T> race(int n, IntFunction<T> task) {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CyclicBarrier barrier = new CyclicBarrier(n);
        List<Future<T>> futures = new ArrayList<>(n);
        try {
            for (int i = 0; i < n; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await();   // ← all block here, then release together (the race window)
                    } catch (BrokenBarrierException e) {
                        throw new IllegalStateException("barrier broken", e);
                    }
                    return task.apply(idx);
                }));
            }
            List<T> results = new ArrayList<>();
            List<Throwable> failures = new ArrayList<>();
            for (Future<T> f : futures) {
                try {
                    results.add(f.get());
                } catch (ExecutionException e) {
                    failures.add(e.getCause() != null ? e.getCause() : e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failures.add(e);
                }
            }
            return new Results<>(results, failures);
        } finally {
            pool.shutdownNow();
            try {
                pool.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
