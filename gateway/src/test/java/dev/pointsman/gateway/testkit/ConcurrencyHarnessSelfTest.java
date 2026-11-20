package dev.pointsman.gateway.testkit;

import org.junit.jupiter.api.Test;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase-1 self-test — the concurrency harness launches, contends, and joins deterministically. */
class ConcurrencyHarnessSelfTest {

    @Test
    void allTasksRunReleaseTogetherAndAreJoined() {
        AtomicInteger counter = new AtomicInteger();
        ConcurrencyHarness.Results<Integer> r = ConcurrencyHarness.race(16, i -> counter.incrementAndGet());
        assertThat(r.successCount()).isEqualTo(16);   // every task ran and was joined
        assertThat(r.failureCount()).isZero();
        assertThat(counter.get()).isEqualTo(16);
    }

    @Test
    void deterministicContention_exactlyOneWinnerForASinglePermit() {
        // 32 racers released together contend for ONE permit — exactly one wins, the rest lose. This only
        // holds if they truly raced (a sequential runner would also see one winner but never contend); the
        // barrier is what makes it a real race resolved atomically by the Semaphore.
        Semaphore onePermit = new Semaphore(1);
        ConcurrencyHarness.Results<String> r = ConcurrencyHarness.race(32, i -> {
            if (onePermit.tryAcquire()) {
                return "won";
            }
            throw new IllegalStateException("lost the race");
        });
        assertThat(r.successCount()).as("exactly one racer wins the single permit").isEqualTo(1);
        assertThat(r.failureCount()).as("the other 31 lose").isEqualTo(31);
    }
}
