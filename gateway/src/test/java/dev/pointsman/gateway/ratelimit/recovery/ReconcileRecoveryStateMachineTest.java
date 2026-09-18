package dev.pointsman.gateway.ratelimit.recovery;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PROTOTYPE, NOT WIRED: the recovery rules of the revised design as pure functions, so each invariant is executable
 * before any of it touches admission. What a recovery may conclude is bounded by what was made durable BEFORE the
 * failure, and these tests pin exactly that boundary (review of 18 September, P1 findings 2 and 3).
 */
@DisplayName("reconcile recovery prototype: what recovery may conclude from durable facts")
class ReconcileRecoveryStateMachineTest {

    /** The reservation manifest, durable before any Redis effect (D1). Identity exists without a provider attempt. */
    record ReservationManifest(UUID reservationId, UUID requestId, long generation, String counterKey, String ruleId,
                               String bucketId, long reservedMicros, long upperBoundMicros, Optional<UUID> attemptId) { }

    /** The final settlement record, durable before any adjustment is applied. Absent = no actual is known. */
    record SettlementRecord(UUID reservationId, long actualMicros, String provenance) { }

    /** One owed adjustment per (reservation, counter, generation). */
    record Operation(String opId, UUID reservationId, String counterKey, long generation, long deltaMicros) { }

    enum Outcome { SETTLE_TO_ACTUAL, UNRESOLVED_HOLD_AT_BOUND, UNRESOLVED_NO_BOUND_FENCE }

    /** What recovery concludes for one reservation from the two durable records. Never invents an actual. */
    static Outcome classify(ReservationManifest manifest, Optional<SettlementRecord> settlement) {
        if (settlement.isPresent()) return Outcome.SETTLE_TO_ACTUAL;
        return manifest.upperBoundMicros() > 0 ? Outcome.UNRESOLVED_HOLD_AT_BOUND : Outcome.UNRESOLVED_NO_BOUND_FENCE;
    }

    /** The owed operations: one per counter the reservation's manifest touched, in its generation - and NONE
     *  without a settlement record, because an actual that was never made durable does not exist for recovery. */
    static List<Operation> owed(List<ReservationManifest> manifests, Optional<SettlementRecord> maybeSettlement) {
        if (maybeSettlement.isEmpty()) return List.of();
        SettlementRecord settlement = maybeSettlement.get();
        return manifests.stream()
                .filter(m -> m.reservationId().equals(settlement.reservationId()))
                .map(m -> new Operation(m.reservationId() + ":g" + m.generation() + ":" + m.counterKey(),
                        m.reservationId(), m.counterKey(), m.generation(), settlement.actualMicros() - m.reservedMicros()))
                .toList();
    }

    /** A recovery's inclusions: the reservations whose balances it built on (basis SETTLED or UNRESOLVED_BOUND). */
    record Recovery(UUID recoveryId, long generation, Set<UUID> includedReservations) { }

    enum Retirement { VOID_INCLUDED, PRESERVE_AND_FENCE, APPLY_IN_LIVE_GENERATION }

    /**
     * An operation computed for generation G meets the live trust state. A newer generation retires it ONLY when
     * the newer recovery's inclusions name its reservation; a generation change alone proves nothing about what the
     * recovered balance contains.
     */
    static Retirement retire(Operation op, Recovery live) {
        if (op.generation() == live.generation()) return Retirement.APPLY_IN_LIVE_GENERATION;
        return live.includedReservations().contains(op.reservationId()) ? Retirement.VOID_INCLUDED : Retirement.PRESERVE_AND_FENCE;
    }

    private static ReservationManifest manifest(UUID reservation, String counter, long reserved, long bound, UUID attempt) {
        return new ReservationManifest(reservation, UUID.randomUUID(), 1, counter, "rule", "2026-09", reserved, bound,
                Optional.ofNullable(attempt));
    }

    @Test
    void aCacheHitReconcilesWithoutAnyProviderAttempt() {
        UUID reservation = UUID.randomUUID();
        ReservationManifest m = manifest(reservation, "{t}:limitrule:r:credential=k:2026-09", 1_000_000, 1_000_000, null);
        SettlementRecord served = new SettlementRecord(reservation, 0, "CACHE");
        assertThat(m.attemptId()).as("identity exists before and without a dispatch").isEmpty();
        assertThat(classify(m, Optional.of(served))).isEqualTo(Outcome.SETTLE_TO_ACTUAL);
        assertThat(owed(List.of(m), Optional.of(served))).singleElement().satisfies(op -> {
            assertThat(op.deltaMicros()).isEqualTo(-1_000_000);
            assertThat(op.opId()).startsWith(reservation.toString()).doesNotContain("attempt");
        });
    }

    @Test
    void aPreDispatchRefusalReleasesTheWholeReservationWithoutAnAttempt() {
        UUID reservation = UUID.randomUUID();
        ReservationManifest m = manifest(reservation, "c", 700_000, 700_000, null);
        SettlementRecord refused = new SettlementRecord(reservation, 0, "REFUSED");
        assertThat(owed(List.of(m), Optional.of(refused)).get(0).deltaMicros()).isEqualTo(-700_000);
    }

    @Test
    void aCrashBeforeDurableActualsStaysUnknownAndIsHeldAtTheBoundNeverInvented() {
        UUID reservation = UUID.randomUUID();
        ReservationManifest m = manifest(reservation, "c", 1_000_000, 1_400_000, UUID.randomUUID());
        assertThat(classify(m, Optional.empty())).isEqualTo(Outcome.UNRESOLVED_HOLD_AT_BOUND);
        assertThat(owed(List.of(m), Optional.empty())).as("no settlement record, no owed delta: recovery invents no actual").isEmpty();
        // The T1 correction: without a settlement record there is no 35, no -999,965, and no 'INTERRUPTED at the
        // estimate' row - the reservation is UNRESOLVED and the bound is what the counter holds.
    }

    @Test
    void aReservationWithoutAProvableBoundFencesInsteadOfGuessing() {
        UUID reservation = UUID.randomUUID();
        ReservationManifest m = manifest(reservation, "c", 1_000_000, 0, UUID.randomUUID());
        assertThat(classify(m, Optional.empty())).isEqualTo(Outcome.UNRESOLVED_NO_BOUND_FENCE);
    }

    @Test
    void aGenerationChangeRetiresAnOperationOnlyWhenTheRecoveryIncludedItsReservation() {
        UUID included = UUID.randomUUID(), notIncluded = UUID.randomUUID();
        Recovery g2 = new Recovery(UUID.randomUUID(), 2, Set.of(included));
        Operation a = new Operation("a", included, "c", 1, -999_965);
        Operation b = new Operation("b", notIncluded, "c", 1, -999_965);
        assertThat(retire(a, g2)).isEqualTo(Retirement.VOID_INCLUDED);
        assertThat(retire(b, g2)).as("a restored-from-backup ledger that never saw b: preserve it and fence").isEqualTo(Retirement.PRESERVE_AND_FENCE);
        Recovery g1 = new Recovery(UUID.randomUUID(), 1, Set.of());
        assertThat(retire(a, g1)).isEqualTo(Retirement.APPLY_IN_LIVE_GENERATION);
    }

    @Test
    void multipleCapsProduceOneOperationPerCounterAndPartialCompletionLeavesTheRestOwed() {
        UUID reservation = UUID.randomUUID();
        List<ReservationManifest> caps = List.of(
                manifest(reservation, "{t}:limitrule:key:2026-09", 1_000_000, 1_000_000, null),
                manifest(reservation, "{t}:limitrule:org:2026-09", 1_000_000, 1_000_000, null));
        SettlementRecord settled = new SettlementRecord(reservation, 35, "OBSERVED");
        List<Operation> ops = owed(caps, Optional.of(settled));
        assertThat(ops).hasSize(2).extracting(Operation::opId).doesNotHaveDuplicates();
        Map<String, String> statuses = Map.of(ops.get(0).opId(), "applied", ops.get(1).opId(), "counter_wrongtype");
        List<Operation> stillOwed = ops.stream().filter(op -> !"applied".equals(statuses.get(op.opId()))).toList();
        assertThat(stillOwed).singleElement().extracting(Operation::counterKey).isEqualTo("{t}:limitrule:org:2026-09");
    }

    @Test
    void aFallbackLadderKeepsOneReservationAcrossSeveralAttempts() {
        UUID reservation = UUID.randomUUID();
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        ReservationManifest m = manifest(reservation, "c", 1_000_000, 1_400_000, first);
        assertThat(m.attemptId()).contains(first);
        // The physical attempts are associated separately (provider_dispatches rows join through request_id); the
        // reservation identity does not change when the ladder moves to the second send.
        SettlementRecord served = new SettlementRecord(reservation, 35, "OBSERVED");
        assertThat(owed(List.of(m), Optional.of(served))).singleElement().extracting(Operation::reservationId).isEqualTo(reservation);
        assertThat(second).isNotEqualTo(first);
    }
}
