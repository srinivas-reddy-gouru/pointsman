package dev.pointsman.gateway.testkit;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase-1 self-test — the resource helpers pass on a clean release AND go red on a leak (mutation-proof
 * discipline applied to the RESOURCE-axis tooling itself, §4.3).
 */
class ResourceReleaseAssertionsSelfTest {

    @Test
    void passesWhenReleasedEvenThoughTheOpThrows() {
        AtomicInteger slot = new AtomicInteger();
        assertThatCode(() ->
                ResourceReleaseAssertions.assertReturnsToBaseline("slot", slot::get, () -> {
                    slot.incrementAndGet();
                    try {
                        throw new RuntimeException("simulated abort");   // the ERROR/abort exit path
                    } finally {
                        slot.decrementAndGet();                          // released in finally → baseline
                    }
                }))
                .doesNotThrowAnyException();
    }

    @Test
    void goesRedWhenTheResourceIsNotReleased() {
        AtomicInteger slot = new AtomicInteger();
        assertThatThrownBy(() ->
                ResourceReleaseAssertions.assertReturnsToBaseline("leaky slot", slot::get, slot::incrementAndGet))
                .isInstanceOf(AssertionError.class);   // acquired, never released → the tool catches it
    }

    @Test
    void growthLoopCatchesALinearLeak() {
        AtomicInteger connections = new AtomicInteger();
        assertThatThrownBy(() ->
                ResourceReleaseAssertions.assertNoGrowthOverIterations(
                        "connections", connections::get, 100, connections::incrementAndGet))
                .isInstanceOf(AssertionError.class);   // 100 acquires, 0 releases → net growth → red
    }
}
