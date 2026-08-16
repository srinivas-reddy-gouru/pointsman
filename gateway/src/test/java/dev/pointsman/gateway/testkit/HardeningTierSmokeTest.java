package dev.pointsman.gateway.testkit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase-1 smoke for the separate hardening tier. Tagged {@code hardening}, so it is EXCLUDED from the fast
 * inner loop (Surefire {@code <excludedGroups>hardening</excludedGroups>}) and runs only under
 * {@code ./mvnw test -Phardening}. This proves the tier is invokable and gated. The real T-CONCURRENCY /
 * T-CHAOS / T-SOAK tests (real Redis/HTTP under sustained load) will live here in Phase 2+ — this uses the
 * concurrency harness so the smoke is a genuine (if trivial) multi-thread run, not {@code assertTrue(true)}.
 */
@Tag("hardening")
class HardeningTierSmokeTest {

    @Test
    void hardeningTierIsInvokableAndTheToolingComposesHere() {
        ConcurrencyHarness.Results<Integer> r = ConcurrencyHarness.race(8, i -> i * i);
        assertThat(r.successCount()).isEqualTo(8);
        assertThat(r.failureCount()).isZero();
    }
}
