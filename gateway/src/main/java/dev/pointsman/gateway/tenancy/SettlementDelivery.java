package dev.pointsman.gateway.tenancy;

import java.util.UUID;

/**
 * Slice S3's S1: the one transaction that lands a settlement's durable consequences - the ledger row (when absent),
 * the charges and the reservation rows' SETTLED state - idempotently on the settlement's event id, so that the
 * journal's settled record can be replayed after a rolled-back transaction or a lost commit acknowledgement and land
 * the same rows exactly once. Implemented by the reservation manifest; the journal and the recorder call it.
 */
public interface SettlementDelivery {

    /** Whether settlements are delivered through this at all (the manifest flag). */
    boolean enabled();

    /** The row, the charges and SETTLED, one transaction. Throws on a payload conflict or a database failure; a throw
     *  leaves nothing of this transaction behind, and the journal record it replays stays. */
    Result deliver(UsageEvent event, UsageEventRepository ledger);

    /** The charges and SETTLED for a row delivered earlier (a reservation block carried over from a replay that ran
     *  with the manifest off). */
    Result deliverReservation(UUID eventId, long micros, SettlementReservation settlement);

    enum Result {
        /** The charges and the SETTLED state were written in this call. */
        SETTLED,
        /** Everything was already in place: a replay of a committed settlement. */
        ALREADY_SETTLED,
        /** The ledger row is in place and the reservation rows no longer exist (retired by retention or lost with a
         *  restored database): nothing further can be settled, and the caller counts it. */
        ROWS_MISSING
    }

    /** The record and the database disagree about a settlement that already exists: never overwritten. */
    final class SettlementConflictException extends RuntimeException {
        public SettlementConflictException(String message) {
            super(message);
        }
    }
}
