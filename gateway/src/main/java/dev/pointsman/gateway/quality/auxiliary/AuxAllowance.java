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
}
