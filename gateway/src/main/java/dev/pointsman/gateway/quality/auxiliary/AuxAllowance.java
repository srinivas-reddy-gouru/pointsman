package dev.pointsman.gateway.quality.auxiliary;

import java.util.UUID;

/** Reserve-then-settle against the operator-funded auxiliary account. {@link QualityAuxLedger} is the real one. */
public interface AuxAllowance {

    /**
     * Reserve {@code boundMicros} - the attempt's own upper-bound cost from {@link AuxBounds} - atomically against the
     * fleet-wide account. Null = the attempt could not be bounded: refused, never admitted on a guess.
     */
    QualityAuxLedger.Result reserve(QualityAuxAttempt.Kind kind, String correlation, Long boundMicros);

    boolean settle(UUID attemptId, Long actualMicros, boolean possiblySent, String note);

    /**
     * Reserve an attempt quoted by {@link AuxBounds#quote}: its bound, with its pricing identity (model and per-1k
     * rates) recorded beside it (review 10, C5). A null quote is an unbounded attempt: refused.
     */
    default QualityAuxLedger.Result reserve(QualityAuxAttempt.Kind kind, String correlation, AuxBounds.Quote quote) {
        return reserve(kind, correlation, quote == null ? (Long) null : Long.valueOf(quote.boundMicros()));
    }
}
