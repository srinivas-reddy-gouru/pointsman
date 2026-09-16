package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.exception.BudgetUnverifiableException;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.Requirements;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.concurrent.Semaphore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The budget gate when the counter store has errored (September 2026 review G10, ruling R9; review of the 15 September
 * stores smoke).
 *
 * <p>{@code deny}, the default, decides on the enforcing cost caps the engine resolved from the in-memory rule snapshot
 * and NEVER reads the ledger: a historical balance is not a reservation, so it could never admit a capped request, and
 * reading it during an outage held every pooled database connection in a stalled soak gateway. Any enforcing cap
 * refuses with a 503, unknown applicability refuses, and only traffic with no enforcing cap passes. {@code allow} admits
 * on the ledger estimate, through a bound on concurrent ledger reads. Rate limits fail open in both.
 */
class BudgetOutageModeTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RegistrySnapshot snapshot = mock(RegistrySnapshot.class);
    private final BudgetOracle oracle = mock(BudgetOracle.class);

    private static final IdentityBundle BUNDLE = TestBundles.expiringAt(null);

    private RequestBudgetGate gate(boolean storeErrored, BudgetFailureMode mode, int enforcingCaps) {
        return gate(storeErrored, mode, enforcingCaps, new Semaphore(4));
    }

    private RequestBudgetGate gate(boolean storeErrored, BudgetFailureMode mode, int enforcingCaps, Semaphore ledger) {
        when(snapshot.isPriced(anyString())).thenReturn(true);
        when(snapshot.cost(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt())).thenReturn(new BigDecimal("0.01"));
        return new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE), meters,
                BUNDLE, Requirements.none(), snapshot, 100, 50, Optional.empty(),
                null, RuleCostVerdict.UNSPOKEN, storeErrored, oracle,
                null, null, null, null, mode, enforcingCaps, ledger);
    }

    private void oracleSays(boolean withinAnswerable, int unanswerable) {
        when(oracle.prove(any(), any(), anyString(), any()))
                .thenReturn(new BudgetOracle.Proof(withinAnswerable, unanswerable));
    }

    private double failClosedActive() {
        var c = meters.find("pointsman_budget_failclosed_active").counter();
        return c == null ? 0.0 : c.count();
    }

    @Test
    @DisplayName("allow: an over-cap deep scope the ledger cannot read is skipped and the request admitted")
    void allowAdmitsWhatItCannotProve() {
        oracleSays(true, 1);
        assertThat(gate(true, BudgetFailureMode.ALLOW, 1).reserve("gpt-4o-mini").allowed())
                .as("the behaviour before the review, under a name that admits what it is")
                .isTrue();
        assertThat(failClosedActive()).as("and the degraded state is visible to an operator").isEqualTo(1.0);
    }

    @Test
    @DisplayName("deny: an enforcing cap refuses with a 503 that is not the budget's 402, and the ledger is never read")
    void denyRefusesAnEnforcingCapWithoutReadingTheLedger() {
        assertThatThrownBy(() -> gate(true, BudgetFailureMode.DENY, 2).reserve("gpt-4o-mini"))
                .isInstanceOf(BudgetUnverifiableException.class)
                .satisfies(e -> {
                    BudgetUnverifiableException b = (BudgetUnverifiableException) e;
                    assertThat(b.getHttpStatus()).as("the gateway cannot tell, so it is not a 402").isEqualTo(503);
                    assertThat(b.getCode()).isEqualTo(BudgetUnverifiableException.CODE);
                    assertThat(b.isRetryable())
                            .as("the LADDER must not hop: every arm is equally unprovable")
                            .isFalse();
                })
                .hasMessageContaining("cannot be verified");
        verifyNoInteractions(oracle);
        assertThat(failClosedActive()).as("still counted: the degraded state is visible in both modes").isEqualTo(1.0);
        assertThat(meters.counter("pointsman.budget.unverifiable_refusals").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("deny: traffic with no enforcing spend cap passes, and the ledger is never read")
    void denyStillAdmitsTrafficWithNoEnforcingCap() {
        assertThat(gate(true, BudgetFailureMode.DENY, 0).reserve("gpt-4o-mini").allowed()).isTrue();
        verifyNoInteractions(oracle);
    }

    @Test
    @DisplayName("deny: when applicability could not be established the request fails closed")
    void denyFailsClosedWhenApplicabilityIsUnknown() {
        assertThatThrownBy(() -> gate(true, BudgetFailureMode.DENY, -1).reserve("gpt-4o-mini"))
                .isInstanceOf(BudgetUnverifiableException.class);
        verifyNoInteractions(oracle);
    }

    @Test
    @DisplayName("deny: a caller already over a readable cap gets the outage's 503, not the ledger's 402")
    void denyRefusesAnOverCapAsTheOutageNotTheLedgersDenial() {
        // Changed by the review of the stores smoke: this used to read the ledger to return a 402. Telling "over" from
        // "cannot tell" is exactly the historical read that is gone, and under deny it could never admit anyway.
        oracleSays(false, 0);
        assertThatThrownBy(() -> gate(true, BudgetFailureMode.DENY, 1).reserve("gpt-4o-mini"))
                .isInstanceOf(BudgetUnverifiableException.class);
        verifyNoInteractions(oracle);
    }

    @Test
    @DisplayName("deny with no oracle at all: still the 503, never the 402's claim that you are over")
    void denyWithNoOracleIsStillAnOutageNotADenial() {
        RequestBudgetGate noOracle = new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE),
                meters, BUNDLE, Requirements.none(), snapshot, 100, 50, Optional.empty(),
                null, RuleCostVerdict.UNSPOKEN, true, null, null, null, null, null,
                BudgetFailureMode.DENY);
        when(snapshot.isPriced(anyString())).thenReturn(true);
        assertThatThrownBy(() -> noOracle.reserve("gpt-4o-mini"))
                .as("the short constructor carries no resolved caps: unknown applicability fails closed")
                .isInstanceOf(BudgetUnverifiableException.class);
    }

    @Test
    @DisplayName("allow: an answerable cap that is genuinely over is a denial, not a 503")
    void allowStillDeniesAnAnswerableCapThatIsOver() {
        oracleSays(false, 0);
        assertThat(gate(true, BudgetFailureMode.ALLOW, 1).reserve("gpt-4o-mini").allowed())
                .as("the caller IS over budget, which the 402 path already says")
                .isFalse();
    }

    @Test
    @DisplayName("allow: ledger reads are bounded - with no permit free the request is the outage's 503, unread")
    void allowLedgerReadsAreBoundedAndOverflowIsTheOutage() {
        oracleSays(true, 0);
        Semaphore none = new Semaphore(0);
        assertThatThrownBy(() -> gate(true, BudgetFailureMode.ALLOW, 1, none).reserve("gpt-4o-mini"))
                .isInstanceOf(BudgetUnverifiableException.class);
        verifyNoInteractions(oracle);
        assertThat(meters.counter("pointsman.budget.ledger_fallback_saturated").count()).isEqualTo(1.0);

        Semaphore one = new Semaphore(1);
        assertThat(gate(true, BudgetFailureMode.ALLOW, 1, one).reserve("gpt-4o-mini").allowed()).isTrue();
        assertThat(one.availablePermits()).as("the permit is returned after the read").isEqualTo(1);
    }

    @Test
    @DisplayName("a healthy store is untouched by the property: the whole thing is inert on the normal path")
    void aHealthyStoreNeverConsultsTheOracle() {
        for (BudgetFailureMode mode : BudgetFailureMode.values()) {
            assertThat(gate(false, mode, 1).reserve("gpt-4o-mini").allowed()).isTrue();
        }
        verifyNoInteractions(oracle);
        assertThat(failClosedActive()).as("nothing degraded, nothing counted").isZero();
    }
}
