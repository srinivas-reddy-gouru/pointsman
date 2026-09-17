package dev.pointsman.loadtest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE RECOVERY GATES JUDGE TRAFFIC BY WHEN IT ARRIVED. A request that started inside the settle allowance and completed
 * after it is not settled traffic. The fault runs of 16 September labelled 48-62 such requests per failing run as
 * settled; none changed a verdict there, but a slower recovery (a request held until a 30 s timeout) would have.
 */
class FaultPhaseAttributionTest {

    @AfterEach
    void reset() {
        FaultScenario.markerNow.set("none");
        FaultScenario.faultRemovedAtMillis.set(0);
    }

    @Test
    @DisplayName("the settle boundary is judged at the instant given, not at whenever the phase is asked for")
    void theBoundaryIsTheInstantGiven() {
        long removedAt = 1_700_000_000_000L;
        FaultScenario.markerNow.set("removed");
        FaultScenario.faultRemovedAtMillis.set(removedAt);
        long allowance = FaultScenario.SETTLE_ALLOWANCE_MS;

        assertThat(FaultScenario.phaseAt(999, removedAt + allowance - 1_000)).isEqualTo(FaultScenario.Phase.RECOVERY_SETTLING);
        assertThat(FaultScenario.phaseAt(999, removedAt + allowance + 1_000)).isEqualTo(FaultScenario.Phase.RECOVERY_SETTLED);
    }

    @Test
    @DisplayName("fire() takes the phase when the request starts, and records that phase when it completes")
    void fireAttributesThePhaseAtStart() throws Exception {
        // fire() needs a gateway, so the call site is pinned in the shipped source: the phase is computed before the
        // send and the completion block records it without recomputing.
        String source = Files.readString(Path.of("src/main/java/dev/pointsman/loadtest/FaultScenario.java"));
        String fire = source.substring(source.indexOf("static void fire(long n)"));
        fire = fire.substring(0, fire.indexOf("\n    }\n"));
        int computed = fire.indexOf("Phase phase = phase((startedAt - startedAtMillis) / 1000);");
        int sent = fire.indexOf("SoakScenario.HTTP.send(");
        int recorded = fire.indexOf("record(phase, klass, replica, status, code, millis);");
        assertThat(computed).as("phase computed from the start instant").isPositive();
        assertThat(computed).as("before the request is sent").isLessThan(sent);
        assertThat(recorded).as("and recorded as computed").isGreaterThan(sent);
        assertThat(fire.substring(sent)).as("never recomputed at completion").doesNotContain("= phase(");
    }
}
