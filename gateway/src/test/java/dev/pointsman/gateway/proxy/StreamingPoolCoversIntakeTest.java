package dev.pointsman.gateway.proxy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-THE-STREAMING-POOL-COVERS-INTAKE. Each provider entry's streaming pool allowed 64
 * connections against an intake ceiling of 256, so four concurrent streams to one provider
 * could exhaust it while the gateway still admitted requests; run live, the overflow hit the
 * first-chunk timeout and failed as a stall. The pool is now the intake ceiling, and this pin
 * holds the relationship at whatever intake an operator configures.
 */
class StreamingPoolCoversIntakeTest {

    private static DynamicChatModelCache withIntake(int intake) {
        return new DynamicChatModelCache(new SimpleMeterRegistry(), ObservationRegistry.NOOP,
                Optional.empty(), intake);
    }

    @Test
    @DisplayName("the per-entry streaming pool is the intake ceiling, whatever it is configured to")
    void thePoolIsTheIntakeCeiling() {
        for (int intake : new int[] {16, 256, 1000}) {
            assertThat(withIntake(intake).streamingPoolSize()).as("intake %d", intake).isEqualTo(intake);
        }
    }

    @Test
    @DisplayName("the pre-derivation arity sizes the pool as if intake were at its default")
    void theConvenienceArityMatchesTheDefaultIntake() {
        assertThat(new DynamicChatModelCache(new SimpleMeterRegistry()).streamingPoolSize()).isEqualTo(256);
    }
}
