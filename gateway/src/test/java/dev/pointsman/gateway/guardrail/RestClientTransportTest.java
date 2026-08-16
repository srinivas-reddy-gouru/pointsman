package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.testkit.ConcurrencyHarness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GR-4 — <b>M-STAMPEDE-COLLAPSES-TO-ONE</b>: the collapsed-to-one claim asserted, not reputed (the
 * "don't eyeball it" instruction cuts both ways). {@link ConcurrencyHarness#race} barrier-releases
 * N threads at a just-changed timeout value against a COUNTING client builder (the ctor seam) and
 * asserts exactly one construction — and that every thread got the same whole client (safe
 * publication's other half). A second race at a changed value pins rebuild-per-CHANGE, not
 * per-observer. Mutation: revert the double-checked synchronized rebuild to the bare volatile
 * check-then-build → N first-observers each build → the count exceeds one → RED.
 */
class RestClientTransportTest {

    @Test
    @DisplayName("M-STAMPEDE-COLLAPSES-TO-ONE: 16 barrier-released first-observers → exactly one build, all threads get the same whole client")
    void stampedeCollapsesToOneBuild() {
        AtomicInteger builds = new AtomicInteger();
        RestClientTransport transport = new RestClientTransport(timeoutMs -> {
            builds.incrementAndGet();
            return RestClient.builder().build();   // a real (cheap) client — whole by construction
        });

        var first = ConcurrencyHarness.race(16, i -> transport.clientFor(500));

        assertThat(first.failures()).as("every racer completes").isEmpty();
        assertThat(builds.get()).as("the stampede collapses to ONE construction").isEqualTo(1);
        assertThat(first.results()).hasSize(16).doesNotContainNull();
        assertThat(first.results().stream().distinct().count())
                .as("all sixteen threads observed the SAME whole client").isEqualTo(1);

        var second = ConcurrencyHarness.race(16, i -> transport.clientFor(900));
        assertThat(second.failures()).isEmpty();
        assertThat(builds.get()).as("a rebuild happens once per CHANGE, not per observer").isEqualTo(2);

        transport.clientFor(900);
        assertThat(builds.get()).as("the steady state is the lock-free fast path — no rebuild").isEqualTo(2);
    }
}
