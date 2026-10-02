package dev.pointsman.gateway.quality;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** AQ12 and AQ15: a receipt verifies only for its own organization, inside its window, untampered. */
class QualityReceiptSealTest {

    static final UUID ORG_A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    static final UUID ORG_B = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    final QualityReceiptSeal seal = new QualityReceiptSeal("pepper-for-tests-only", 24);

    QualityReceipt receipt(long issuedAt) {
        return new QualityReceipt("dec-1", ORG_A, "model-x", "profile", 3L, "servingkey", "qualified", issuedAt);
    }

    @Test
    void verifiesForItsOwnOrganizationAndCarriesTheServedFacts() {
        long now = 1_800_000_000_000L;
        String wire = seal.seal(receipt(now)).orElseThrow();
        QualityReceiptSeal.Opened o = seal.open(wire, ORG_A, now + 1000);
        assertThat(o.verdict()).isEqualTo(QualityReceiptSeal.Verdict.OK);
        assertThat(o.receipt().servedModel()).isEqualTo("model-x");
    }

    @Test
    void anotherOrganizationCannotVerifyIt() {
        long now = 1_800_000_000_000L;
        String wire = seal.seal(receipt(now)).orElseThrow();
        assertThat(seal.open(wire, ORG_B, now).verdict()).isEqualTo(QualityReceiptSeal.Verdict.BAD_SIGNATURE);
    }

    @Test
    void lateEvidenceIsRefusedAfterTheWindowAndTamperingFails() {
        long now = 1_800_000_000_000L;
        String wire = seal.seal(receipt(now)).orElseThrow();
        assertThat(seal.open(wire, ORG_A, now + 25 * 3_600_000L).verdict()).isEqualTo(QualityReceiptSeal.Verdict.EXPIRED);
        String[] parts = wire.substring(3).split("\\.");
        String forged = QualityReceipt.WIRE_PREFIX
                + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                        "{\"d\":\"dec-1\",\"o\":\"00000000-0000-0000-0000-00000000000a\",\"m\":\"cheaper\",\"sk\":\"s\",\"st\":\"qualified\",\"iat\":1800000000000}".getBytes())
                + "." + parts[1];
        assertThat(seal.open(forged, ORG_A, now).verdict()).isEqualTo(QualityReceiptSeal.Verdict.BAD_SIGNATURE);
        assertThat(seal.open("q1.not-base64!.x", ORG_A, now).verdict()).isEqualTo(QualityReceiptSeal.Verdict.MALFORMED);
        assertThat(seal.open("v2.something", ORG_A, now).verdict()).isEqualTo(QualityReceiptSeal.Verdict.NOT_A_RECEIPT);
    }

    @Test
    void withoutAPepperNothingIsSealed() {
        assertThat(new QualityReceiptSeal("", 24).seal(receipt(1L))).isEmpty();
    }
}
