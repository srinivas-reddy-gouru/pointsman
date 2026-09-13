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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * G10 (September 2026 review, ruling R9): when the counter store errors, admission falls through
 * to the ledger oracle - which can answer for the credential, the principal and the derived app
 * and org scopes, and returns null for an authored deep scope, the platform ceiling and any model-
 * or session-keyed cap. Those were skipped and counted, and a request with no answerable cap left
 * was admitted: "under budget" where the truth was "nothing was checked".
 *
 * <p>That behaviour is unchanged and is now named {@code allow}. The default is {@code deny},
 * which refuses with a retryable 503 rather than admitting spend it cannot verify - and bites
 * ONLY when a cap actually applies and cannot be proved, so unbudgeted traffic is untouched
 * during an outage. See {@link BudgetFailureMode} for why the default differs from the majority
 * default for RATE limits, which fail open here as everywhere.
 */
class BudgetOutageModeTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RegistrySnapshot snapshot = mock(RegistrySnapshot.class);
    private final BudgetOracle oracle = mock(BudgetOracle.class);

    private static final IdentityBundle BUNDLE = TestBundles.expiringAt(null);

    private RequestBudgetGate gate(boolean storeErrored, BudgetFailureMode mode) {
        when(snapshot.isPriced(anyString())).thenReturn(true);
        when(snapshot.cost(anyString(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt())).thenReturn(new BigDecimal("0.01"));
        return new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE), meters,
                BUNDLE, Requirements.none(), snapshot, 100, 50, Optional.empty(),
                null, RuleCostVerdict.UNSPOKEN, storeErrored, oracle,
                null, null, null, null, mode);
    }

    private void oracleSays(boolean withinAnswerable, int unanswerable) {
        when(oracle.prove(any(), any(), anyString(), any()))
                .thenReturn(new BudgetOracle.Proof(withinAnswerable, unanswerable));
        when(oracle.withinBudget(any(), any(), anyString(), any())).thenReturn(withinAnswerable);
    }

    private double failClosedActive() {
        var c = meters.find("pointsman_budget_failclosed_active").counter();
        return c == null ? 0.0 : c.count();
    }

    @Test
    @DisplayName("allow: an over-cap deep scope the ledger cannot read is skipped and the request admitted")
    void allowAdmitsWhatItCannotProve() {
        oracleSays(true, 1);
        assertThat(gate(true, BudgetFailureMode.ALLOW).reserve("gpt-4o-mini").allowed())
                .as("the behaviour before this review, now under a name that admits what it is")
                .isTrue();
        assertThat(failClosedActive()).as("and the degraded state is visible to an operator").isEqualTo(1.0);
    }

    @Test
    @DisplayName("deny: the same request is refused with a 503 that is not the budget's 402")
    void denyRefusesWhatItCannotProve() {
        oracleSays(true, 1);
        assertThatThrownBy(() -> gate(true, BudgetFailureMode.DENY).reserve("gpt-4o-mini"))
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
        assertThat(failClosedActive()).as("still counted: the degraded state is visible in both modes").isEqualTo(1.0);
        assertThat(meters.counter("pointsman.budget.unverifiable_refusals").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("deny: readable historical spend is not an atomic reservation")
    void denyRefusesEvenReadableCaps() {
        oracleSays(true, 0);
        assertThatThrownBy(() -> gate(true, BudgetFailureMode.DENY).reserve("gpt-4o-mini"))
                .isInstanceOf(BudgetUnverifiableException.class);
    }

    @Test
    void denyStillAdmitsTrafficWithNoApplicableCap() {
        when(oracle.prove(any(), any(), anyString(), any()))
                .thenReturn(new BudgetOracle.Proof(true, 0, 0));
        assertThat(gate(true, BudgetFailureMode.DENY).reserve("gpt-4o-mini").allowed()).isTrue();
    }

    @Test
    @DisplayName("deny: an over-cap AND unreadable mix is the 402, not the 503 - being over wins")
    void anOverCapWinsOverUnverifiability() {
        // The ordering the review pass found untested: withinAnswerable=false says the caller IS
        // over a cap the ledger could read, which is a money stop the 402 already names. The 503
        // is for "cannot tell", so it must not swallow a cap that actually spoke.
        oracleSays(false, 2);
        assertThat(gate(true, BudgetFailureMode.DENY).reserve("gpt-4o-mini").allowed()).isFalse();
        assertThat(meters.find("pointsman.budget.unverifiable_refusals").counter())
                .as("no 503 was raised: the caller is over budget, which is not an outage")
                .isNull();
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
                .as("nothing can be proved, so it is the same condition, not a different one")
                .isInstanceOf(BudgetUnverifiableException.class);
    }

    @Test
    @DisplayName("an answerable cap that is genuinely over is a denial in both modes, not a 503")
    void anOverCapIsStillADenialNotAnOutage() {
        oracleSays(false, 0);
        for (BudgetFailureMode mode : BudgetFailureMode.values()) {
            assertThat(gate(true, mode).reserve("gpt-4o-mini").allowed())
                    .as("%s: the caller IS over budget, which the 402 path already says", mode)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("a healthy store is untouched by the property: the whole thing is inert on the normal path")
    void aHealthyStoreNeverConsultsTheOracle() {
        for (BudgetFailureMode mode : BudgetFailureMode.values()) {
            assertThat(gate(false, mode).reserve("gpt-4o-mini").allowed()).isTrue();
        }
        org.mockito.Mockito.verifyNoInteractions(oracle);
        assertThat(failClosedActive()).as("nothing degraded, nothing counted").isZero();
    }
}
