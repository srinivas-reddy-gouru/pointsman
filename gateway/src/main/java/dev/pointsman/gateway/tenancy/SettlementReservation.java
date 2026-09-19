package dev.pointsman.gateway.tenancy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Slice S3: the reservation a settlement record settles, carried INSIDE the journal's settled record so that a replay
 * needs nothing from the process that observed the usage. Plain fields, no logic: this is a durable shape.
 *
 * <p>One entry per cost counter the manifest prepared and ADMITTED for the request. {@code legacyAdjustment} says what
 * the pre-S4 Redis adjustment - the one {@code LimitRuleEngine.Count.reconcile} still runs BEFORE this record is
 * written - actually did to that counter: {@code APPLIED} (the delta ran, or none was needed), {@code FENCED} (the
 * script refused it: the counter is lost or from another generation), {@code UNKNOWN} (the call threw: not applied,
 * applied without acknowledgement, or partially applied), {@code NOT_APPLIED} (skipped because an earlier counter's
 * call threw), {@code NONE} (never reserved). These become the row's {@code apply_state} as {@code LEGACY_<outcome>},
 * and NONE of them is a replayable OWED operation: the adjustment either already happened or must be resolved by the
 * recovery procedure, never re-run from these rows (design section 6b). {@code DEFERRED} (slice S4b, behind
 * {@code pointsman.budget.reconcile.transaction-first}) means the adjustment was NOT run: the settlement transaction
 * writes it as OWED with the operation's identity, and the applier runs it afterwards.
 */
public final class SettlementReservation {
    public String tag;
    public long generation;
    public List<Counter> counters = new ArrayList<>();

    public static final class Counter {
        public UUID counterReservationId;
        public String counterKey;
        public UUID ruleId;
        public String bucketId;
        public long periodStartMs;
        public long periodEndMs;
        public long reservedMicros;
        public long upperBoundMicros;
        public long generation;
        public String legacyAdjustment;
    }

    /** Money to micros, the one conversion every settlement amount goes through (the engine's arithmetic). */
    public static long micros(java.math.BigDecimal cost) {
        return cost == null ? 0 : cost.movePointRight(6).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
    }

    public List<UUID> ids() {
        List<UUID> ids = new ArrayList<>(counters.size());
        for (Counter c : counters) ids.add(c.counterReservationId);
        return ids;
    }
}
