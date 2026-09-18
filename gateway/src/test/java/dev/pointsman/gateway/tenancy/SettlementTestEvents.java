package dev.pointsman.gateway.tenancy;

import java.math.BigDecimal;
import java.util.UUID;

/** Test-side access to the package-private identity setters: an identified row carrying a settlement block. */
public final class SettlementTestEvents {
    private SettlementTestEvents() { }

    public static UsageEvent settling(UUID requestId, BigDecimal cost, int totalTokens, SettlementReservation reservation) {
        UsageEvent event = new UsageEvent(UUID.randomUUID(), null, null, UUID.randomUUID(), "model", "provider",
                totalTokens / 2, totalTokens - totalTokens / 2, totalTokens, cost, false, null, 200, null, 5L,
                null, "UPSTREAM", UUID.randomUUID(), "OBSERVED");
        event.requestIdentity(requestId, "client-" + requestId);
        event.journalIdentity(requestId);   // the journal's rule: an identified row's event id IS its request id
        event.settlement(reservation);
        return event;
    }

    public static SettlementReservation reservation(String tag, long generation, SettlementReservation.Counter... counters) {
        SettlementReservation s = new SettlementReservation();
        s.tag = tag;
        s.generation = generation;
        for (SettlementReservation.Counter c : counters) s.counters.add(c);
        return s;
    }

    public static SettlementReservation.Counter counter(UUID id, String key, String bucket, long reservedMicros, long generation, String legacy) {
        SettlementReservation.Counter c = new SettlementReservation.Counter();
        c.counterReservationId = id;
        c.counterKey = key;
        c.ruleId = UUID.randomUUID();
        c.bucketId = bucket;
        c.periodStartMs = 1_000;
        c.periodEndMs = 2_000;
        c.reservedMicros = reservedMicros;
        c.upperBoundMicros = reservedMicros;
        c.generation = generation;
        c.legacyAdjustment = legacy;
        return c;
    }
}
