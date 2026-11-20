package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.quality.adjudication.Adjudication;
import dev.pointsman.gateway.quality.adjudication.Adjudicator;
import dev.pointsman.gateway.quality.adjudication.EvaluationBatch;
import dev.pointsman.gateway.quality.adjudication.EvaluationSpec;
import dev.pointsman.gateway.quality.adjudication.OrderStatistic;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntToDoubleFunction;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The optional tail-latency GATE in qualification (15 Oct 2026). Reward-weighted latency did not move the bandit off a
 * slow model in the live evaluation (adaptive-q1, T120), so latency is a boundary on what may be chosen, decided with
 * the same simultaneous guarantee as the label bounds: exact, distribution-free order-statistic intervals counted in
 * the Bonferroni family. Latency only ever removes a qualification.
 */
class LatencyGateAdjudicationTest {

    static final EvaluationSpec.ModelRef CHEAP = AdjudicatorTest.CHEAP;
    static final EvaluationSpec.ModelRef BASE = AdjudicatorTest.BASE;

    static EvaluationSpec gated(EvaluationSpec.Latency latency) {
        EvaluationSpec s = AdjudicatorTest.spec(List.of("all"), 0.85, 0.05, 0.05);
        return new EvaluationSpec(s.schema(), s.profileId(), s.rubric(), s.baseline(), s.candidates(), s.groups(), s.qMin(),
                s.delta(), s.severeMax(), s.confidence(), s.method(), s.design(), s.corpusSha256(), s.evidenceTtlDays(),
                s.scope(), s.pipeline(), s.illustrative(), s.manifest(), s.auditWindow(), latency);
    }

    /** n rows, `succ` successes, row i's latency from `ms`. */
    static void rows(List<EvaluationBatch.Row> out, EvaluationSpec.ModelRef m, int n, int succ, IntToDoubleFunction ms) {
        for (int i = 0; i < n; i++) {
            out.add(new EvaluationBatch.Row("t" + i, "all", m.model(), m.modelVersion(), i < succ ? "success" : "failure",
                    false, null, ms.applyAsDouble(i)));
        }
    }

    static Adjudication run(EvaluationSpec spec, List<EvaluationBatch.Row> rows) {
        EvaluationSpec f = AdjudicatorTest.frozen(spec, rows);
        f = new EvaluationSpec(f.schema(), f.profileId(), f.rubric(), f.baseline(), f.candidates(), f.groups(), f.qMin(),
                f.delta(), f.severeMax(), f.confidence(), f.method(), f.design(), f.corpusSha256(), f.evidenceTtlDays(),
                f.scope(), f.pipeline(), f.illustrative(), f.manifest(), f.auditWindow(), spec.latency());
        return Adjudicator.adjudicate(f, "spec", AdjudicatorTest.batch(rows), "batch");
    }

    /** Latencies spread evenly over [lo, hi) in a task order unrelated to the outcome order. */
    static IntToDoubleFunction spread(double lo, double hi, int n) {
        return i -> lo + (hi - lo) * ((i * 37L) % n) / n;
    }

    @Test
    void theOrderStatisticIntervalIsTheTextbookOne() {
        double[] x = new double[100];
        for (int i = 0; i < 100; i++) x[i] = 100 - i;   // 1..100, unsorted on purpose
        OrderStatistic.Interval median = OrderStatistic.twoSided(x, 0.5, 0.05);
        assertThat(median.lower()).isEqualTo(40.0);      // x(40), x(61): the classical 95% median interval at n = 100
        assertThat(median.upper()).isEqualTo(61.0);
        // n = 10 cannot bound a p95 from above at 95%: P(all ten below the p95) = 0.95^10 = 0.60 < 0.975.
        assertThat(OrderStatistic.twoSided(java.util.Arrays.copyOf(x, 10), 0.95, 0.05).upper()).isNull();
        assertThatThrownBy(() -> OrderStatistic.twoSided(new double[0], 0.95, 0.05)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void itCoversTheTrueQuantileAtLeastAtTheNominalRate() {
        RandomGenerator r = RandomGenerator.of("L64X128MixRandom");
        double truth = -Math.log(0.05);                  // the exponential(1) p95
        int covered = 0;
        int reps = 2000;
        for (int k = 0; k < reps; k++) {
            double[] x = new double[200];
            for (int i = 0; i < x.length; i++) x[i] = -Math.log(1.0 - r.nextDouble());
            OrderStatistic.Interval iv = OrderStatistic.twoSided(x, 0.95, 0.10);
            if (iv.lower() != null && iv.upper() != null && iv.lower() <= truth && truth <= iv.upper()) covered++;
        }
        assertThat(covered / (double) reps).isGreaterThanOrEqualTo(0.88);   // nominal 0.90, MC sd ~0.007, conservative
    }

    @Test
    void aFastCandidateWithQualifyingLabelsQualifiesAndTheFamilyGrows() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, 400, 390, spread(800, 1200, 400));
        rows(r, BASE, 400, 380, spread(1000, 1500, 400));
        Adjudication a = run(gated(new EvaluationSpec.Latency(0.95, 1.5)), r);
        assertThat(a.candidates().get(CHEAP.key()).verdict()).isEqualTo(Adjudication.Verdict.QUALIFIED);
        assertThat(a.familySize()).isEqualTo(1 * (2 * 1 + 1) + 1 + 1);
        assertThat(a.latency()).containsKeys(CHEAP.key(), BASE.key());
        assertThat(a.latency().get(CHEAP.key()).n()).isEqualTo(400);
        assertThat(a.statement()).contains("Latency gate: p95 within 1.5000x");
    }

    @Test
    void aSlowCandidateIsRejectedThoughItsLabelsWouldQualify() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, 400, 390, spread(4000, 6000, 400));
        rows(r, BASE, 400, 380, spread(1000, 1500, 400));
        Adjudication.CandidateResult c = run(gated(new EvaluationSpec.Latency(0.95, 1.5)), r).candidates().get(CHEAP.key());
        assertThat(c.verdict()).isEqualTo(Adjudication.Verdict.REJECTED);
        assertThat(c.reasons()).anyMatch(s -> s.contains("too slow"));
        // the control: the same rows without the gate qualify
        assertThat(run(AdjudicatorTest.spec(List.of("all"), 0.85, 0.05, 0.05), r).candidates().get(CHEAP.key()).verdict())
                .isEqualTo(Adjudication.Verdict.QUALIFIED);
    }

    @Test
    void aCandidateTheBoundsCannotSeparateFromTheLimitIsInsufficient() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, 400, 390, spread(1000, 1500, 400));
        rows(r, BASE, 400, 380, spread(1000, 1500, 400));   // identical tails, ratio 1.0: neither shown within nor beyond
        Adjudication.CandidateResult c = run(gated(new EvaluationSpec.Latency(0.95, 1.0)), r).candidates().get(CHEAP.key());
        assertThat(c.verdict()).isEqualTo(Adjudication.Verdict.INSUFFICIENT);
        assertThat(c.reasons()).anyMatch(s -> s.startsWith("latency: upper p95 bound"));
    }

    @Test
    void latencyNeverCreatesAQualification() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, 400, 200, spread(10, 20, 400));      // very fast, half wrong
        rows(r, BASE, 400, 380, spread(1000, 1500, 400));
        assertThat(run(gated(new EvaluationSpec.Latency(0.95, 1.5)), r).candidates().get(CHEAP.key()).verdict())
                .isEqualTo(Adjudication.Verdict.REJECTED);
    }

    @Test
    void underAGateEveryLabelledRowMustCarryItsLatency() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, 50, 50, i -> 100);
        rows(r, BASE, 50, 50, i -> 100);
        r.set(7, new EvaluationBatch.Row("t7", "all", CHEAP.model(), CHEAP.modelVersion(), "success", false, null));
        Adjudication a = run(gated(new EvaluationSpec.Latency(0.95, 1.5)), r);
        assertThat(a.status()).isEqualTo(Adjudication.Status.REFUSED);
        assertThat(a.refusal()).contains("latency_ms");
    }

    @Test
    void withoutAGateLatencyIsNotAnInputAndNothingChanges() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, 400, 390, spread(4000, 6000, 400));
        rows(r, BASE, 400, 380, spread(1000, 1500, 400));
        Adjudication a = run(AdjudicatorTest.spec(List.of("all"), 0.85, 0.05, 0.05), r);
        assertThat(a.familySize()).isEqualTo(3);
        assertThat(a.latency()).isNull();
        assertThat(QualityEpochService.canonical(a)).doesNotContain("latency");
        assertThat(QualityEpochService.canonical(AdjudicatorTest.spec(List.of("all"), 0.85, 0.05, 0.05)))
                .doesNotContain("latency");
        assertThat(QualityEpochService.canonical(new EvaluationBatch.Row("t", "all", "m", "v", "success", false, null)))
                .doesNotContain("latency");
    }

    @Test
    void anAbsoluteSloQualifiesOrRejectsOnTheCandidatesOwnBoundsWithoutABaselineInterval() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, 400, 390, spread(2000, 3000, 400));   // p95 ~2.95 s
        rows(r, BASE, 400, 380, spread(500, 800, 400));       // far faster: irrelevant to an absolute SLO
        Adjudication five = run(gated(new EvaluationSpec.Latency(0.95, null, 5000.0)), r);
        assertThat(five.candidates().get(CHEAP.key()).verdict()).isEqualTo(Adjudication.Verdict.QUALIFIED);
        assertThat(five.familySize()).isEqualTo(3 + 1);                 // the candidate's interval only
        assertThat(five.latency()).containsOnlyKeys(CHEAP.key());
        assertThat(five.statement()).contains("p95 at most 5000 ms");
        Adjudication.CandidateResult two = run(gated(new EvaluationSpec.Latency(0.95, null, 2000.0)), r)
                .candidates().get(CHEAP.key());
        assertThat(two.verdict()).isEqualTo(Adjudication.Verdict.REJECTED);
        assertThat(two.reasons()).anyMatch(s -> s.contains("> max_ms 2000: the evidence shows it is too slow"));
        // both declared: each must hold (the relative one fails here, 2.95 s against a 0.8 s baseline at 1.5x)
        Adjudication both = run(gated(new EvaluationSpec.Latency(0.95, 1.5, 5000.0)), r);
        assertThat(both.candidates().get(CHEAP.key()).verdict()).isEqualTo(Adjudication.Verdict.REJECTED);
        assertThat(both.familySize()).isEqualTo(3 + 2);
    }

    @Test
    void theGateIsValidatedAndNeedsAManifest() {
        assertThat(Adjudicator.validateSpec(gated(new EvaluationSpec.Latency(0.95, null, null))))
                .anyMatch(e -> e.contains("ratio_max (relative to the baseline), max_ms"));
        assertThat(Adjudicator.validateSpec(gated(new EvaluationSpec.Latency(0.95, null, -1.0))))
                .anyMatch(e -> e.contains("latency.max_ms"));
        assertThat(Adjudicator.validateSpec(gated(new EvaluationSpec.Latency(0.999, 1.5))))
                .anyMatch(e -> e.contains("latency.quantile"));
        assertThat(Adjudicator.validateSpec(gated(new EvaluationSpec.Latency(0.95, 0.0))))
                .anyMatch(e -> e.contains("latency.ratio_max"));
        EvaluationSpec s = gated(new EvaluationSpec.Latency(0.95, 1.5));
        EvaluationSpec window = new EvaluationSpec(s.schema(), s.profileId(), s.rubric(), s.baseline(), s.candidates(),
                List.of("all"), s.qMin(), s.delta(), s.severeMax(), s.confidence(), s.method(), s.design(), null,
                s.evidenceTtlDays(), new EvaluationSpec.Scope(List.of("00000000-0000-0000-0000-00000000000a")), s.pipeline(),
                s.illustrative(), null, new EvaluationSpec.AuditWindow("2030-01-01T00:00:00Z", "2030-01-02T00:00:00Z"),
                s.latency());
        assertThat(Adjudicator.validateSpec(window)).anyMatch(e -> e.contains("a latency gate needs a manifest"));
    }
}
