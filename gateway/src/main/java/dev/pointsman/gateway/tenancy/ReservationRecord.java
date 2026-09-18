package dev.pointsman.gateway.tenancy;

import java.util.UUID;

/**
 * Slice S3: a settlement's reservation obligation carried over by a replay that ran with the manifest OFF. The ledger
 * row was delivered; the charges and the SETTLED state were not, and turning a feature off must not erase work created
 * while it was on. The journal keeps this as {@code <event_id>.reservation} until a replay with the manifest on
 * completes it. Plain fields: a durable shape.
 */
public final class ReservationRecord {
    public UUID eventId;
    public long micros;
    public SettlementReservation settlement;
}
