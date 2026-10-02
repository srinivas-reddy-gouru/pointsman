package dev.pointsman.gateway.quality.auxiliary;

import java.util.UUID;

/** Reserve-then-settle against the operator-funded auxiliary account. {@link QualityAuxLedger} is the real one. */
public interface AuxAllowance {

    QualityAuxLedger.Result reserve(QualityAuxAttempt.Kind kind, String correlation);

    boolean settle(UUID attemptId, Long actualMicros, boolean possiblySent, String note);
}
