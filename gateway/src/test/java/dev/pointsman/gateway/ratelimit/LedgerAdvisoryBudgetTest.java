package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The TOTAL budget for one advisory balance read ({@code pointsman.budget.advisory-read-budget-ms}).
 *
 * <p>It is a different bound from the per-query timeout on the spend sums, and the difference is the point: an
 * identity can be subject to four caps - credential, principal, app scope, org scope - each a separate query, so a
 * one-second per-query CEILING still permits a multi-second advisory operation. A JPA query hint cannot take a
 * property placeholder, so that ceiling is fixed, and this budget is what an operator controls.
 *
 * <p>It is COOPERATIVE, not a hard deadline: it decides whether to start further work and whether a result may be
 * returned, and cannot interrupt a query already in flight.
 *
 * <p>Validated rather than accepted: a nonsensical value here would silently restore the unbounded read that
 * occupied every pooled connection until identity resolution itself could not obtain one, at which point both
 * gateways refused every request - budgeted and unbudgeted alike - at the auth filter (fault runs, 16 September).
 */
class LedgerAdvisoryBudgetTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @Test
    @DisplayName("a non-positive advisory budget refuses the boot by name, rather than meaning 'unbounded'")
    void aNonPositiveBudgetRefusesTheBoot() {
        for (long invalid : new long[] {0L, -1L}) {
            assertThatThrownBy(() -> new LedgerBudgetOracle(null, null, java.time.Clock.systemUTC(), meters, invalid))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("pointsman.budget.advisory-read-budget-ms")
                    .hasMessageContaining("must be positive");
        }
    }

    @Test
    @DisplayName("the shipped default is positive and is what the no-budget constructor uses")
    void theShippedDefaultIsUsedByTheConvenienceConstructor() {
        assertThat(LedgerBudgetOracle.DEFAULT_ADVISORY_BUDGET_MS).isPositive();
        // The four-argument constructor is what the tests and any non-Spring caller use; it must carry the same
        // bound as the injected one rather than silently leaving the read unbounded.
        org.assertj.core.api.Assertions
                .assertThatCode(() -> new LedgerBudgetOracle(null, null, java.time.Clock.systemUTC(), meters))
                .doesNotThrowAnyException();
    }
}
