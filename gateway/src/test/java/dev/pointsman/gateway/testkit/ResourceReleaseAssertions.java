package dev.pointsman.gateway.testkit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase-1 RESOURCE-axis tooling. The suite has ~7 single-shot "slot released" checks but <b>0 leak/growth
 * assertions</b> and no systematic all-exit-path matrix (why-the-tests-missed-these §4.4, refined). These
 * helpers assert a resource gauge (concurrency slot, budget reservation counter, open connections, retained
 * buffers) returns to <b>baseline on every exit path — success, error, AND abort</b> — and, under a sustained
 * loop, shows <b>no net growth</b> (the streaming/connection/reservation leak class, #6404/#12685).
 */
public final class ResourceReleaseAssertions {

    private ResourceReleaseAssertions() { }

    /** A body that may throw (an aborting/erroring path is a first-class case here, not an exception). */
    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    /**
     * Assert {@code gauge} returns to its pre-op value after {@code op} runs — <b>whether {@code op}
     * succeeds or throws</b>. Use it to prove a slot/reservation/connection is released on the error and
     * abort paths, not just the happy path.
     */
    public static void assertReturnsToBaseline(String what, java.util.function.LongSupplier gauge,
                                               ThrowingRunnable op) {
        long baseline = gauge.getAsLong();
        Throwable thrown = null;
        try {
            op.run();
        } catch (Throwable t) {
            thrown = t;   // an abort/error is expected on some paths — we still require release
        }
        long after = gauge.getAsLong();
        assertThat(after)
                .as("%s must return to baseline %d after the op (thrown=%s) — resource released on this exit path",
                        what, baseline, thrown)
                .isEqualTo(baseline);
    }

    /**
     * Run {@code op} {@code iterations} times and assert the gauge shows <b>no net growth</b> vs baseline —
     * linear-growth leak detection. Each iteration's throw is swallowed (an abort loop is a valid leak probe).
     */
    public static void assertNoGrowthOverIterations(String what, java.util.function.LongSupplier gauge,
                                                    int iterations, ThrowingRunnable op) {
        long baseline = gauge.getAsLong();
        for (int i = 0; i < iterations; i++) {
            try {
                op.run();
            } catch (Exception ignored) {
                // an aborting op is a valid leak probe — we only care whether the gauge grows
            }
        }
        long after = gauge.getAsLong();
        assertThat(after)
                .as("%s leaked: gauge grew from %d to %d over %d iterations", what, baseline, after, iterations)
                .isEqualTo(baseline);
    }
}
