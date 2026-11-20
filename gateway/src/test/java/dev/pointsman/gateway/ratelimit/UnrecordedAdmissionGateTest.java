package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.exception.AdmissionUnrecordedException;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.Requirements;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Slice S3: a reservation that was made in Redis and could not be recorded ADMITTED refuses in {@code reserve()} -
 * the call the ladder makes before every provider dispatch (ModelRouter) - whatever the failure mode says, with the
 * accounting code the journal already uses. The engine's own test shows the verdict; this shows the gate acts on it.
 */
class UnrecordedAdmissionGateTest {

    private RequestBudgetGate gate(BudgetFailureMode mode) {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        java.util.UUID id = java.util.UUID.randomUUID();
        return new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE), meters,
                TestBundles.bundle(id, true, id, id, id, dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE,
                        dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE, dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE,
                        dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE, java.util.List.of()),
                Requirements.none(), mock(RegistrySnapshot.class), 100, 50, Optional.empty(), null,
                RuleCostVerdict.UNRECORDED, false, null, null, null, null, null, mode, 1, null);
    }

    @Test
    void anUnrecordedReservationRefusesBeforeAnyDispatchUnderDeny() {
        assertThatThrownBy(() -> gate(BudgetFailureMode.DENY).reserve("gpt-4o-mini"))
                .isInstanceOf(AdmissionUnrecordedException.class)
                .hasMessageContaining("Refused before any provider dispatch");
    }

    @Test
    void anUnrecordedReservationRefusesUnderAllowTooTheGuaranteeIsNotAModeSetting() {
        AdmissionUnrecordedException refusal = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> gate(BudgetFailureMode.ALLOW).reserve("gpt-4o-mini"), AdmissionUnrecordedException.class);
        assertThat(refusal).isNotNull();
        assertThat(refusal.getHttpStatus()).isEqualTo(503);
        assertThat(refusal.getCode()).isEqualTo(dev.pointsman.gateway.exception.ErrorCodes.ACCOUNTING_UNAVAILABLE);
        assertThat(refusal.isRetryable()).as("the ladder must not hop: every arm is equally unrecordable").isFalse();
    }

    // fast-refusal v6: the verdicts reserve() refuses on for every model are decided before routing reads anything.
    private RequestBudgetGate gate(RuleCostVerdict verdict, boolean storeErrored, BudgetFailureMode mode, int enforcingCaps) {
        java.util.UUID id = java.util.UUID.randomUUID();
        return new RequestBudgetGate(new AffordabilityFilter(BigDecimal.ONE), new SimpleMeterRegistry(),
                TestBundles.bundle(id, true, id, id, id, dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE,
                        dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE, dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE,
                        dev.pointsman.gateway.identity.IdentityBundle.Limits.NONE, java.util.List.of()),
                Requirements.none(), mock(RegistrySnapshot.class), 100, 50, Optional.empty(), null,
                verdict, storeErrored, null, null, null, "gpt-load", null, mode, enforcingCaps, null);
    }

    @Test
    void anUnrecordedVerdictIsDecidedBeforeAnyModelIsNamed() {
        assertThatThrownBy(() -> gate(RuleCostVerdict.UNRECORDED, false, BudgetFailureMode.DENY, 1).refuseIfDecided())
                .isInstanceOf(AdmissionUnrecordedException.class);
        assertThatThrownBy(() -> gate(RuleCostVerdict.UNRECORDED, false, BudgetFailureMode.ALLOW, 1).refuseIfDecided())
                .isInstanceOf(AdmissionUnrecordedException.class);
    }

    @Test
    void aDenyModeCounterOutageWithAnEnforcingCapIsDecided() {
        assertThatThrownBy(() -> gate(RuleCostVerdict.UNSPOKEN, true, BudgetFailureMode.DENY, 2).refuseIfDecided())
                .isInstanceOf(dev.pointsman.gateway.exception.BudgetUnverifiableException.class);
        assertThatThrownBy(() -> gate(RuleCostVerdict.UNSPOKEN, true, BudgetFailureMode.DENY, -1).refuseIfDecided())
                .as("unknown applicability refuses, as reserve() does")
                .isInstanceOf(dev.pointsman.gateway.exception.BudgetUnverifiableException.class);
    }

    @Test
    void aFencedTagIsDecided() {
        assertThatThrownBy(() -> gate(RuleCostVerdict.FENCED, false, BudgetFailureMode.ALLOW, 1).refuseIfDecided())
                .isInstanceOf(dev.pointsman.gateway.exception.BudgetRecoveringException.class);
    }

    /** Control (passes before and after v6): what depends on the model or on the ledger is left to reserve(). */
    @Test
    void verdictsThatDependOnTheModelOrTheLedgerAreNotDecided() {
        gate(RuleCostVerdict.ADMIT, false, BudgetFailureMode.DENY, 1).refuseIfDecided();
        gate(RuleCostVerdict.REFUSE, false, BudgetFailureMode.DENY, 1).refuseIfDecided();
        gate(RuleCostVerdict.UNSPOKEN, false, BudgetFailureMode.DENY, 1).refuseIfDecided();
        gate(RuleCostVerdict.UNSPOKEN, true, BudgetFailureMode.ALLOW, 1).refuseIfDecided();
        gate(RuleCostVerdict.UNSPOKEN, true, BudgetFailureMode.DENY, 0).refuseIfDecided();
    }
}
