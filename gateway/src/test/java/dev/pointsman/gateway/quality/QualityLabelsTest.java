package dev.pointsman.gateway.quality;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The replay function (AQ10, AQ11, AQ13, AQ25): raw events in any order give the same labels and counts. */
class QualityLabelsTest {

    static final UUID ORG = UUID.fromString("00000000-0000-0000-0000-00000000000a");

    static QualityEvent ev(String decision, QualitySource source, String identity, String external, long revision,
                           QualityOutcome outcome, boolean severe) {
        return new QualityEvent(ORG, source, identity, external, revision, decision, "m1", "p", 1L, "sk", "ek",
                "rubric", "1", outcome, severe, QualityEvent.Status.OBSERVED, QualityEvent.Lane.NONE, null, null,
                "h", Instant.EPOCH, Instant.EPOCH);
    }

    @Test
    void aq10_orderDuplicatesAndRevisionsReproduceTheSameState() {
        List<QualityEvent> events = new ArrayList<>(List.of(
                ev("d1", QualitySource.TRUSTED_VALIDATOR, "v1", "x1", 0, QualityOutcome.FAILURE, false),
                ev("d1", QualitySource.TRUSTED_VALIDATOR, "v1", "x1", 1, QualityOutcome.SUCCESS, false),   // correction
                ev("d2", QualitySource.TRUSTED_VALIDATOR, "v1", "x2", 0, QualityOutcome.FAILURE, true),
                ev("d3", QualitySource.TRUSTED_VALIDATOR, "v1", "x3", 0, QualityOutcome.UNKNOWN, false)));
        var expected = QualityLabels.count(QualityLabels.derive(events));
        assertThat(expected.get(QualitySource.Namespace.TRUSTED))
                .isEqualTo(new QualityLabels.Counts(1, 1, 1, 0, 0));
        Random rnd = new Random(7);
        for (int i = 0; i < 25; i++) {
            List<QualityEvent> shuffled = new ArrayList<>(events);
            Collections.shuffle(shuffled, rnd);
            assertThat(QualityLabels.count(QualityLabels.derive(shuffled))).isEqualTo(expected);
        }
    }

    @Test
    void aq11_severalSourcesOnOneDecisionAreOneLabelAndDisagreementStaysVisible() {
        List<QualityEvent> agree = List.of(
                ev("d1", QualitySource.TRUSTED_VALIDATOR, "v1", "a", 0, QualityOutcome.SUCCESS, false),
                ev("d1", QualitySource.TRUSTED_VALIDATOR, "v2", "b", 0, QualityOutcome.SUCCESS, false));
        assertThat(QualityLabels.count(QualityLabels.derive(agree)).get(QualitySource.Namespace.TRUSTED).independent())
                .isEqualTo(1);

        List<QualityEvent> conflict = List.of(
                ev("d1", QualitySource.TRUSTED_VALIDATOR, "v1", "a", 0, QualityOutcome.SUCCESS, false),
                ev("d1", QualitySource.TRUSTED_VALIDATOR, "v2", "b", 0, QualityOutcome.FAILURE, false));
        QualityLabels.Counts c = QualityLabels.count(QualityLabels.derive(conflict)).get(QualitySource.Namespace.TRUSTED);
        assertThat(c.independent()).isZero();
        assertThat(c.conflicts()).isEqualTo(1);

        List<QualityEvent> goldWins = List.of(
                ev("d1", QualitySource.TRUSTED_VALIDATOR, "v1", "a", 0, QualityOutcome.SUCCESS, false),
                ev("d1", QualitySource.REVIEWED_GOLD, "v9", "g", 0, QualityOutcome.FAILURE, false));
        QualityLabels.Counts g = QualityLabels.count(QualityLabels.derive(goldWins)).get(QualitySource.Namespace.TRUSTED);
        assertThat(g).isEqualTo(new QualityLabels.Counts(0, 1, 0, 0, 1));   // gold decides, the override is counted
    }

    @Test
    void aq25_proxyAndVoluntaryNeverReachTheTrustedCounts() {
        List<QualityEvent> events = List.of(
                ev("d1", QualitySource.JUDGE_PROXY, "judge", "j", 0, QualityOutcome.SUCCESS, false),
                ev("d2", QualitySource.VOLUNTARY, "k1", "r", 0, QualityOutcome.SUCCESS, false),
                ev("d2", QualitySource.VOLUNTARY, "k2", "s", 0, QualityOutcome.SUCCESS, false));
        Map<QualitySource.Namespace, QualityLabels.Counts> counts = QualityLabels.count(QualityLabels.derive(events));
        assertThat(counts.get(QualitySource.Namespace.TRUSTED).independent()).isZero();
        assertThat(counts.get(QualitySource.Namespace.PROXY).independent()).isEqualTo(1);
        assertThat(counts.get(QualitySource.Namespace.VOLUNTARY).independent()).isEqualTo(1);   // one decision, one label
    }

    @Test
    void aq13_noLabelsNoCountsWhateverHappenedOperationally() {
        assertThat(QualityLabels.count(QualityLabels.derive(List.of())).values())
                .allMatch(c -> c.independent() == 0 && c.conflicts() == 0);
        List<QualityEvent> unknowns = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            unknowns.add(ev("d" + i, QualitySource.TRUSTED_VALIDATOR, "v1", "x" + i, 0, QualityOutcome.UNKNOWN, false));
        }
        assertThat(QualityLabels.count(QualityLabels.derive(unknowns)).get(QualitySource.Namespace.TRUSTED).independent())
                .isZero();
    }
}
