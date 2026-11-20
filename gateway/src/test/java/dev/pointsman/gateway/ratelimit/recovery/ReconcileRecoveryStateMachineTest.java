package dev.pointsman.gateway.ratelimit.recovery;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PROTOTYPE, NOT WIRED: the recovery rules of budget-recovery.md (revision 5, sections 4.2, 4.4 and 4.5) as pure
 * functions, so each invariant is executable before any of it touches admission. Review of the first version found
 * the model too thin: inclusion as a set of ids, one reservation id shared by several counters, retirement on any
 * generation difference. This version carries what 4.5 requires - one counter_reservation per counter, the
 * inclusion's basis and amount, the recovery that made it, and the durable late-settlement adjustment - and pins
 * that a recovery concludes only what its durable facts support.
 */
@DisplayName("reconcile recovery prototype: what recovery may conclude from durable facts (4.2, 4.4, 4.5)")
class ReconcileRecoveryStateMachineTest {

    // ── the durable records ──

    /** One counter_reservation per counter the request reserved on (4.2), durable before any Redis effect. */
    record CounterReservation(UUID counterReservationId, UUID requestId, long generation, String counterKey,
                              long reservedMicros, long upperBoundMicros, Optional<UUID> firstAttemptId) { }

    /** The final settlement record (usage_charges, 4.3): one per counter reservation, durable before any apply. */
    record Charge(UUID counterReservationId, long micros, String provenance) { }

    /** One owed adjustment for one counter reservation in one generation (4.4 marker identity). */
    record Operation(String opId, UUID counterReservationId, String counterKey, long generation, long deltaMicros) { }

    enum Basis { SETTLED, UNRESOLVED_BOUND }

    /** recovery_inclusions (4.5): what recovery R, producing generation G, built the counter's balance on. */
    record Inclusion(UUID recoveryId, long generation, UUID counterReservationId, String counterKey, Basis basis, long includedMicros) { }

    /** budget_adjustments (4.5): the durable late-settlement correction bound to one recovery. */
    record Adjustment(UUID recoveryId, UUID counterReservationId, long deltaMicros, long generation, String state) { }

    /** The tag's live trust: the current recovery, its generation, and its inclusions. */
    record LiveTrust(UUID recoveryId, long generation, List<Inclusion> inclusions) {
        Optional<Inclusion> inclusionOf(UUID counterReservationId) {
            return inclusions.stream().filter(i -> i.counterReservationId().equals(counterReservationId)).findFirst();
        }
    }

    // ── the rules ──

    enum Outcome { SETTLE_TO_ACTUAL, UNRESOLVED_HOLD_AT_BOUND, UNRESOLVED_NO_BOUND_FENCE }

    static Outcome classify(CounterReservation r, Optional<Charge> charge) {
        if (charge.isPresent()) return Outcome.SETTLE_TO_ACTUAL;
        return r.upperBoundMicros() > 0 ? Outcome.UNRESOLVED_HOLD_AT_BOUND : Outcome.UNRESOLVED_NO_BOUND_FENCE;
    }

    /** No charge record, no operation: recovery invents no actual. */
    static Optional<Operation> owed(CounterReservation r, Optional<Charge> charge) {
        return charge.map(c -> new Operation(r.counterReservationId() + ":g" + r.generation(), r.counterReservationId(),
                r.counterKey(), r.generation(), c.micros() - r.reservedMicros()));
    }

    enum Retirement { APPLY_IN_LIVE_GENERATION, VOID_INCLUDED_SETTLED, ADJUST_BOUND_TO_RECOVERY, PRESERVE_AND_FENCE, REFUSE_FUTURE_GENERATION }

    record Decision(Retirement retirement, Optional<Adjustment> adjustment) { }

    /**
     * An operation computed for generation g meets the live trust (R, G). 4.5's protocol: in its own generation it
     * applies; in an older generation it is retired ONLY through R's inclusion of its counter reservation - a
     * SETTLED inclusion already holds the actual (void); an UNRESOLVED_BOUND inclusion holds the bound U, and the
     * actual A creates the durable adjustment (A - U) bound to R in G; no inclusion means the balance's coverage of
     * this charge is not established (preserve, fence). A generation the trust store does not know is refused.
     */
    static Decision retire(Operation op, Charge charge, CounterReservation r, LiveTrust live) {
        if (op.generation() > live.generation()) return new Decision(Retirement.REFUSE_FUTURE_GENERATION, Optional.empty());
        if (op.generation() == live.generation()) return new Decision(Retirement.APPLY_IN_LIVE_GENERATION, Optional.empty());
        Optional<Inclusion> inclusion = live.inclusionOf(op.counterReservationId());
        if (inclusion.isEmpty()) return new Decision(Retirement.PRESERVE_AND_FENCE, Optional.empty());
        Inclusion i = inclusion.get();
        if (i.basis() == Basis.SETTLED) return new Decision(Retirement.VOID_INCLUDED_SETTLED, Optional.empty());
        long delta = charge.micros() - i.includedMicros();   // A - U, never against the reservation's own estimate
        return new Decision(Retirement.ADJUST_BOUND_TO_RECOVERY,
                Optional.of(new Adjustment(live.recoveryId(), r.counterReservationId(), delta, live.generation(), "PENDING")));
    }

    enum PendingOutcome { APPLY, VOID_SUPERSEDED, PRESERVE_NOT_INCLUDED, REFUSE_FUTURE_GENERATION, REFUSE_RECOVERY_MISMATCH }

    /**
     * A pending adjustment bound to recovery R (generation G) meets the live trust. It applies only under (R, G). A
     * LATER recovery voids it only when that recovery's inclusions name the adjustment's counter reservation (its
     * snapshot then contained the settlement, 4.5's review scenario); a later recovery without that inclusion has not
     * established coverage, so the adjustment is preserved and the tag fenced. A generation the trust store does not
     * know, or a different recovery id on the SAME generation, is an inconsistency the caller must not retire silently.
     */
    static PendingOutcome applyPending(Adjustment a, LiveTrust live) {
        if (a.generation() > live.generation()) return PendingOutcome.REFUSE_FUTURE_GENERATION;
        if (a.generation() == live.generation()) {
            return a.recoveryId().equals(live.recoveryId()) ? PendingOutcome.APPLY : PendingOutcome.REFUSE_RECOVERY_MISMATCH;
        }
        return live.inclusionOf(a.counterReservationId()).isPresent() ? PendingOutcome.VOID_SUPERSEDED : PendingOutcome.PRESERVE_NOT_INCLUDED;
    }

    // ── resolving a PREPARED reservation after a crash (4.2; review of 18 September, P1 finding 3) ──

    enum PreparedOutcome { ADMITTED, RELEASED, UNRESOLVED_HOLD }

    /** What Redis can say about the reserve marker {tag}:rsv:<id>:g<gen> at recovery time. */
    record RedisEvidence(boolean epochTrustedAndUnchanged, boolean markerPresent) { }

    /**
     * A row still PREPARED after a crash: the reserve may or may not have been applied, and the request may or may not
     * have been dispatched. The marker proves admission. Its ABSENCE proves non-admission only while the epoch that
     * would have held it is trusted and unchanged - after a Redis loss, restore, expiry or an untrusted generation a
     * missing marker is missing evidence, not evidence. Dispatch evidence (a dispatch intent or a provider dispatch
     * row for the request) proves admission on its own. Anything short of proof keeps the reservation UNRESOLVED,
     * held at its bound, and never RELEASED.
     */
    static PreparedOutcome resolvePrepared(RedisEvidence redis, boolean dispatchEvidence) {
        if (redis.markerPresent() || dispatchEvidence) return PreparedOutcome.ADMITTED;
        if (redis.epochTrustedAndUnchanged()) return PreparedOutcome.RELEASED;
        return PreparedOutcome.UNRESOLVED_HOLD;
    }

    // ── fixtures ──

    private static final String KEY_COUNTER = "{t}:limitrule:key:credential=k:2026-09";
    private static final String ORG_COUNTER = "{t}:limitrule:org:org=o:2026-09";

    private static CounterReservation reservation(String counter, long reserved, long bound, UUID attempt) {
        return new CounterReservation(UUID.randomUUID(), UUID.randomUUID(), 1, counter, reserved, bound, Optional.ofNullable(attempt));
    }

    private static Charge charge(CounterReservation r, long micros) {
        return new Charge(r.counterReservationId(), micros, "OBSERVED");
    }

    // ── identity and what recovery may conclude (4.2, 4.3) ──

    @Test
    void aCacheHitReconcilesWithoutAnyProviderAttempt() {
        CounterReservation r = reservation(KEY_COUNTER, 1_000_000, 1_000_000, null);
        Charge served = new Charge(r.counterReservationId(), 0, "CACHE");
        assertThat(r.firstAttemptId()).isEmpty();
        assertThat(classify(r, Optional.of(served))).isEqualTo(Outcome.SETTLE_TO_ACTUAL);
        assertThat(owed(r, Optional.of(served))).get().satisfies(op -> assertThat(op.deltaMicros()).isEqualTo(-1_000_000));
    }

    @Test
    void aPreDispatchRefusalReleasesTheWholeReservationWithoutAnAttempt() {
        CounterReservation r = reservation(KEY_COUNTER, 700_000, 700_000, null);
        assertThat(owed(r, Optional.of(new Charge(r.counterReservationId(), 0, "REFUSED"))).get().deltaMicros()).isEqualTo(-700_000);
    }

    @Test
    void aCrashBeforeDurableActualsStaysUnknownAndIsHeldAtTheBoundNeverInvented() {
        CounterReservation r = reservation(KEY_COUNTER, 1_000_000, 1_400_000, UUID.randomUUID());
        assertThat(classify(r, Optional.empty())).isEqualTo(Outcome.UNRESOLVED_HOLD_AT_BOUND);
        assertThat(owed(r, Optional.empty())).as("no charge record, no owed delta").isEmpty();
    }

    @Test
    void aReservationWithoutAProvableBoundFencesInsteadOfGuessing() {
        CounterReservation r = reservation(KEY_COUNTER, 1_000_000, 0, UUID.randomUUID());
        assertThat(classify(r, Optional.empty())).isEqualTo(Outcome.UNRESOLVED_NO_BOUND_FENCE);
    }

    @Test
    void severalCapsAreSeveralCounterReservationsWithDistinctOperations() {
        UUID request = UUID.randomUUID();
        CounterReservation key = new CounterReservation(UUID.randomUUID(), request, 1, KEY_COUNTER, 1_000_000, 1_000_000, Optional.empty());
        CounterReservation org = new CounterReservation(UUID.randomUUID(), request, 1, ORG_COUNTER, 1_000_000, 1_000_000, Optional.empty());
        assertThat(key.counterReservationId()).isNotEqualTo(org.counterReservationId());
        Operation opKey = owed(key, Optional.of(charge(key, 35))).get();
        Operation opOrg = owed(org, Optional.of(charge(org, 35))).get();
        assertThat(opKey.opId()).isNotEqualTo(opOrg.opId());
        // Partial completion: one applied, one refused; the refused one is still owed on its own.
        Map<String, String> statuses = Map.of(opKey.opId(), "applied", opOrg.opId(), "counter_wrongtype");
        assertThat(List.of(opKey, opOrg).stream().filter(op -> !"applied".equals(statuses.get(op.opId()))).toList())
                .singleElement().extracting(Operation::counterKey).isEqualTo(ORG_COUNTER);
    }

    @Test
    void aFallbackLadderKeepsOneReservationPerCounterAcrossSeveralAttempts() {
        UUID first = UUID.randomUUID();
        CounterReservation r = reservation(KEY_COUNTER, 1_000_000, 1_400_000, first);
        assertThat(r.firstAttemptId()).contains(first);
        assertThat(owed(r, Optional.of(charge(r, 35))).get().counterReservationId()).isEqualTo(r.counterReservationId());
    }

    // ── retirement through inclusions (4.5) ──

    @Test
    void aSettledInclusionVoidsTheOldOperationWithoutAnAdjustment() {
        CounterReservation r = reservation(KEY_COUNTER, 1_000_000, 1_400_000, null);
        Charge c = charge(r, 35);
        Operation op = owed(r, Optional.of(c)).get();   // generation 1
        UUID r2 = UUID.randomUUID();
        LiveTrust live = new LiveTrust(r2, 2, List.of(new Inclusion(r2, 2, r.counterReservationId(), KEY_COUNTER, Basis.SETTLED, 35)));
        Decision d = retire(op, c, r, live);
        assertThat(d.retirement()).isEqualTo(Retirement.VOID_INCLUDED_SETTLED);
        assertThat(d.adjustment()).isEmpty();
    }

    @Test
    void anUnresolvedBoundInclusionFollowedByTheActualCreatesTheDurableAdjustmentAgainstTheBound() {
        CounterReservation r = reservation(KEY_COUNTER, 1_000_000, 1_400_000, null);
        Charge c = charge(r, 35);
        Operation op = owed(r, Optional.of(c)).get();
        UUID r2 = UUID.randomUUID();
        LiveTrust live = new LiveTrust(r2, 2, List.of(new Inclusion(r2, 2, r.counterReservationId(), KEY_COUNTER, Basis.UNRESOLVED_BOUND, 1_000_000)));
        Decision d = retire(op, c, r, live);
        assertThat(d.retirement()).isEqualTo(Retirement.ADJUST_BOUND_TO_RECOVERY);
        assertThat(d.adjustment()).get().satisfies(a -> {
            assertThat(a.deltaMicros()).as("A - U, the correction tracked in the recovery generation").isEqualTo(-999_965);
            assertThat(a.generation()).isEqualTo(2);
            assertThat(a.recoveryId()).isEqualTo(r2);
            assertThat(a.state()).isEqualTo("PENDING");
        });
        assertThat(op.deltaMicros()).as("the old operation's own delta is NOT what is applied").isEqualTo(-999_965);
    }

    @Test
    void anInclusionAtABoundLargerThanTheEstimateStillCorrectsAgainstTheBound() {
        CounterReservation r = reservation(KEY_COUNTER, 1_000_000, 1_400_000, null);
        Charge c = charge(r, 35);
        UUID r2 = UUID.randomUUID();
        LiveTrust live = new LiveTrust(r2, 2, List.of(new Inclusion(r2, 2, r.counterReservationId(), KEY_COUNTER, Basis.UNRESOLVED_BOUND, 1_400_000)));
        assertThat(retire(owed(r, Optional.of(c)).get(), c, r, live).adjustment()).get()
                .extracting(Adjustment::deltaMicros).isEqualTo(35L - 1_400_000L);
    }

    @Test
    void partialInclusionAcrossCapsRetiresOneCounterAndPreservesTheOther() {
        UUID request = UUID.randomUUID();
        CounterReservation key = new CounterReservation(UUID.randomUUID(), request, 1, KEY_COUNTER, 1_000_000, 1_000_000, Optional.empty());
        CounterReservation org = new CounterReservation(UUID.randomUUID(), request, 1, ORG_COUNTER, 1_000_000, 1_000_000, Optional.empty());
        UUID r2 = UUID.randomUUID();
        LiveTrust live = new LiveTrust(r2, 2, List.of(new Inclusion(r2, 2, key.counterReservationId(), KEY_COUNTER, Basis.SETTLED, 35)));
        assertThat(retire(owed(key, Optional.of(charge(key, 35))).get(), charge(key, 35), key, live).retirement()).isEqualTo(Retirement.VOID_INCLUDED_SETTLED);
        assertThat(retire(owed(org, Optional.of(charge(org, 35))).get(), charge(org, 35), org, live).retirement())
                .as("the org counter's coverage is not established: preserve and fence").isEqualTo(Retirement.PRESERVE_AND_FENCE);
    }

    @Test
    void aMissingInclusionPreservesAndFencesAndAFutureGenerationIsRefused() {
        CounterReservation r = reservation(KEY_COUNTER, 1_000_000, 1_000_000, null);
        Charge c = charge(r, 35);
        Operation op = owed(r, Optional.of(c)).get();
        assertThat(retire(op, c, r, new LiveTrust(UUID.randomUUID(), 2, List.of())).retirement()).isEqualTo(Retirement.PRESERVE_AND_FENCE);
        Operation future = new Operation(op.opId(), op.counterReservationId(), op.counterKey(), 3, op.deltaMicros());
        assertThat(retire(future, c, r, new LiveTrust(UUID.randomUUID(), 2, List.of())).retirement()).isEqualTo(Retirement.REFUSE_FUTURE_GENERATION);
        assertThat(retire(op, c, r, new LiveTrust(UUID.randomUUID(), 1, List.of())).retirement()).isEqualTo(Retirement.APPLY_IN_LIVE_GENERATION);
    }

    @Test
    void anotherRecoveryBeforeThePendingAdjustmentAppliesVoidsIt() {
        // 4.5's review scenario: R1 includes an unresolved $20 hold; the actual $5 produces a pending -$15 for R1;
        // R2 runs before it reaches Redis and includes $5 as SETTLED; the R1 adjustment then finds G2 and is void.
        CounterReservation r = reservation(KEY_COUNTER, 20_000_000, 20_000_000, UUID.randomUUID());
        Charge c = charge(r, 5_000_000);
        UUID r1 = UUID.randomUUID(), r2 = UUID.randomUUID();
        LiveTrust g1 = new LiveTrust(r1, 2, List.of(new Inclusion(r1, 2, r.counterReservationId(), KEY_COUNTER, Basis.UNRESOLVED_BOUND, 20_000_000)));
        Adjustment pending = retire(owed(r, Optional.of(c)).get(), c, r, g1).adjustment().get();
        assertThat(pending.deltaMicros()).isEqualTo(-15_000_000);
        LiveTrust g2 = new LiveTrust(r2, 3, List.of(new Inclusion(r2, 3, r.counterReservationId(), KEY_COUNTER, Basis.SETTLED, 5_000_000)));
        assertThat(applyPending(pending, g2)).as("never subtracts the $15 a second time").isEqualTo(PendingOutcome.VOID_SUPERSEDED);
        assertThat(applyPending(pending, g1)).isEqualTo(PendingOutcome.APPLY);
    }

    @Test
    void aPendingAdjustmentIsNeverRetiredSilentlyByAFutureGenerationARecoveryMismatchOrAnUncoveredRecovery() {
        CounterReservation r = reservation(KEY_COUNTER, 20_000_000, 20_000_000, UUID.randomUUID());
        UUID r1 = UUID.randomUUID();
        Adjustment pending = new Adjustment(r1, r.counterReservationId(), -15_000_000, 2, "PENDING");
        assertThat(applyPending(pending, new LiveTrust(UUID.randomUUID(), 1, List.of())))
                .as("a generation the trust store has not reached").isEqualTo(PendingOutcome.REFUSE_FUTURE_GENERATION);
        assertThat(applyPending(pending, new LiveTrust(UUID.randomUUID(), 2, List.of())))
                .as("the same generation under a different recovery id is an inconsistency, not a supersession").isEqualTo(PendingOutcome.REFUSE_RECOVERY_MISMATCH);
        assertThat(applyPending(pending, new LiveTrust(UUID.randomUUID(), 3, List.of())))
                .as("a later recovery that did not include the reservation has not covered the correction").isEqualTo(PendingOutcome.PRESERVE_NOT_INCLUDED);
    }

    @Test
    void aPreparedReservationIsReleasedOnlyWhenTheUnchangedTrustedEpochShowsNoMarkerAndNothingWasDispatched() {
        // The review's scenario: Redis accepted the reserve, the provider was called while PostgreSQL still said
        // PREPARED, then the gateway crashed and Redis lost its marker. Missing evidence must not read as "never called".
        assertThat(resolvePrepared(new RedisEvidence(true, true), false)).isEqualTo(PreparedOutcome.ADMITTED);
        assertThat(resolvePrepared(new RedisEvidence(false, false), true)).as("dispatch evidence proves admission").isEqualTo(PreparedOutcome.ADMITTED);
        assertThat(resolvePrepared(new RedisEvidence(true, false), false)).as("the epoch that would hold the marker is intact and empty").isEqualTo(PreparedOutcome.RELEASED);
        assertThat(resolvePrepared(new RedisEvidence(false, false), false)).as("Redis lost, restored, expired or untrusted: hold, never release").isEqualTo(PreparedOutcome.UNRESOLVED_HOLD);
    }
}
