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

    enum Result {
        /** The charges and the SETTLED state were written in this call. */
        SETTLED,
        /** Everything was already in place: a replay of a committed settlement. */
        ALREADY_SETTLED,
        /** The ledger row is in place and the reservation rows no longer exist, and the record's own period end lies
         *  past the retention horizon: retention retired them, provably. Nothing further can be settled; the record
         *  has done its work. */
        RETIRED,
        /** The ledger row is in place and the reservation rows no longer exist WITHOUT retention explaining it (a
         *  database restored to before PREPARE, or anything else): the record is the only recovery evidence for those
         *  counters - their identities, amounts and generations - and the caller KEEPS it, retrying later. Resolved by
         *  a person (Step 3, B4): the evidence report counts it in its counters' floor, an attestation that includes it
         *  records that (V64), and only then {@code POST /admin/budget/held/{event}/archive} moves it intact into the
         *  journal's archive area. Never acknowledged, never deleted. */
        EVIDENCE_HELD
    }

    /** The record and the database disagree about a settlement that already exists: never overwritten. */
    final class SettlementConflictException extends RuntimeException {
        public SettlementConflictException(String message) {
            super(message);
        }
    }
}
