package dev.pointsman.gateway.pipeline;

import dev.pointsman.gateway.exception.AdmissionUnrecordedException;
import dev.pointsman.gateway.exception.BudgetRecoveringException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Fast-refusal (9 Nov 2026): the manifest's UNRECORDED refusal is a clean pre-send refusal (no failure-ledger row, so the
 *  503 is not held by a journal write on stalled storage); a fenced-budget refusal is not. No Spring context. */
class CleanPreSendRefusalTest {
    @Test
    void manifestUnrecordedIsACleanPreSendRefusalWithItsOwnReason() {
        var e = new AdmissionUnrecordedException("the durable record of the reservation could not be written");
        assertThat(RequestAdmission.isCleanPreSendRefusal(e)).isTrue();
        assertThat(RequestAdmission.cleanPreSendRefusalReason(e)).isEqualTo("manifest_unrecorded");
    }

    @Test
    void otherTypedRefusalsAreNot() {
        assertThat(RequestAdmission.isCleanPreSendRefusal(new BudgetRecoveringException("fenced"))).isFalse();
        assertThat(RequestAdmission.isCleanPreSendRefusal(new RuntimeException("x"))).isFalse();
        assertThat(RequestAdmission.cleanPreSendRefusalReason(new RuntimeException("x"))).isNull();
    }
}
