package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.quality.adjudication.Adjudication;
import dev.pointsman.gateway.quality.adjudication.Adjudicator;
import dev.pointsman.gateway.quality.adjudication.EvaluationBatch;
import dev.pointsman.gateway.quality.adjudication.EvaluationSpec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The adjudication rule against the acceptance matrix (AQ03, AQ04, AQ18-AQ24). Every expected verdict here follows
 * from the frozen spec and the counts; none is restated from the implementation. Specs are ILLUSTRATIVE: the
 * thresholds are fixture values, not production thresholds.
 *
 * <p>Since the review-07 repair a batch must be EXACTLY its spec's manifest. These are interval-arithmetic tests, so
 * {@link #run} freezes the manifest from the rows each test lays down (every batch here is a complete cohort by
 * construction); membership itself is pinned in {@code QualityEvidenceIntegrityTest} and the two negative controls at
 * the end of aq23.
 */
class AdjudicatorTest {

    static final EvaluationSpec.ModelRef CHEAP = new EvaluationSpec.ModelRef("cheap-model", "2026-01");
    static final EvaluationSpec.ModelRef BASE = new EvaluationSpec.ModelRef("base-model", "2026-01");

    static EvaluationSpec spec(List<String> groups, double qMin, double delta, double severeMax) {
        return new EvaluationSpec(EvaluationSpec.SCHEMA, "support-extract", new EvaluationSpec.Rubric("fields", "3"),
                BASE, List.of(CHEAP), groups, qMin, delta, severeMax, 0.95, EvaluationSpec.METHOD,
                EvaluationSpec.DESIGN_INDEPENDENT, null, 90, new EvaluationSpec.Scope(List.of()),
                new EvaluationSpec.Pipeline("group_default", null, List.of(), List.of(), "none"), true, null, null);
    }

    /** The spec with its manifest frozen from these rows: each task in its group, answered by the models listed. */
    static EvaluationSpec frozen(EvaluationSpec s, List<EvaluationBatch.Row> rows) {
        java.util.Map<String, EvaluationSpec.ManifestTask> tasks = new java.util.LinkedHashMap<>();
        for (EvaluationBatch.Row r : rows) {
            EvaluationSpec.ManifestTask t = tasks.get(r.taskId());
            List<String> models = new ArrayList<>(t == null ? List.of() : t.models());
            if (!models.contains(r.model())) models.add(r.model());
            tasks.put(r.taskId(), new EvaluationSpec.ManifestTask(r.taskId(), t == null ? r.group() : t.group(), models));
        }
        return new EvaluationSpec(s.schema(), s.profileId(), s.rubric(), s.baseline(), s.candidates(), s.groups(), s.qMin(),
                s.delta(), s.severeMax(), s.confidence(), s.method(), s.design(), null, s.evidenceTtlDays(), s.scope(),
                s.pipeline(), s.illustrative(), new EvaluationSpec.Manifest(List.copyOf(tasks.values())), null);
    }

    /** n rows for one model and group: `succ` successes, `severe` severe failures, `missing` unlabelled rows. */
    static void rows(List<EvaluationBatch.Row> out, EvaluationSpec.ModelRef m, String group, int n, int succ,
                     int severe, int missing) {
        for (int i = 0; i < n; i++) {
            String outcome = i < succ ? "success" : i < n - missing ? "failure" : "missing";
            boolean sev = outcome.equals("failure") && i - succ < severe;
            out.add(new EvaluationBatch.Row(group + "-" + i, group, m.model(), m.modelVersion(), outcome, sev, null));
        }
    }

    static EvaluationBatch batch(List<EvaluationBatch.Row> rows) {
        return new EvaluationBatch(EvaluationBatch.SCHEMA, null, null, rows);
    }

    static Adjudication run(EvaluationSpec spec, List<EvaluationBatch.Row> rows) {
        return Adjudicator.adjudicate(frozen(spec, rows), "spec", batch(rows), "batch");
    }

    @Test
    void aq03_aFastCheapModelThatFailsHardTasksIsRejectedNotQualifiedBySpeed() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "chat", 400, 372, 0, 0);
        rows(r, CHEAP, "code", 400, 120, 0, 0);
        rows(r, BASE, "chat", 400, 380, 0, 0);
        rows(r, BASE, "code", 400, 360, 0, 0);
        Adjudication a = run(spec(List.of("chat", "code"), 0.85, 0.05, 0.05), r);
        assertThat(a.status()).isEqualTo(Adjudication.Status.ADJUDICATED);
        assertThat(a.candidates().get(CHEAP.key()).verdict()).isEqualTo(Adjudication.Verdict.REJECTED);
        assertThat(a.candidates().get(CHEAP.key()).groups().get("code").verdict()).isEqualTo(Adjudication.Verdict.REJECTED);
        // Chat alone is not enough either: 372/400 against a 380/400 baseline cannot show it is within delta of the
        // baseline at the simultaneous level (lower minus baseline upper ~ -0.08), so the cell is INSUFFICIENT.
        assertThat(a.candidates().get(CHEAP.key()).groups().get("chat").verdict()).isEqualTo(Adjudication.Verdict.INSUFFICIENT);
        assertThat(a.candidates().get(CHEAP.key()).groups().get("chat").reasons()).anyMatch(reason -> reason.contains("baseline upper"));
    }

    @Test
    void aq04_aCheapModelThatIsTrulyBestQualifies() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "chat", 400, 380, 0, 0);
        rows(r, CHEAP, "code", 400, 360, 0, 0);
        rows(r, BASE, "chat", 400, 360, 0, 0);
        rows(r, BASE, "code", 400, 320, 0, 0);
        Adjudication a = run(spec(List.of("chat", "code"), 0.85, 0.05, 0.05), r);
        assertThat(a.candidates().get(CHEAP.key()).verdict()).isEqualTo(Adjudication.Verdict.QUALIFIED);
        assertThat(a.familySize()).isEqualTo(2 * (2 * 1 + 1));
        assertThat(a.alphaPerInterval()).isCloseTo(0.05 / 6, org.assertj.core.data.Offset.offset(1e-15));
        assertThat(a.illustrative()).isTrue();
        assertThat(a.statement()).contains("ILLUSTRATIVE");
    }

    @Test
    void aq19_meanAboveThresholdButLowerBoundBelowIsNotQualifiedAndSaysWhy() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "all", 20, 19, 0, 0);     // 95 % observed, n = 20
        rows(r, BASE, "all", 20, 19, 0, 0);
        Adjudication a = run(spec(List.of("all"), 0.90, 0.05, 0.10), r);
        Adjudication.CandidateResult c = a.candidates().get(CHEAP.key());
        assertThat(c.verdict()).isEqualTo(Adjudication.Verdict.INSUFFICIENT);
        assertThat(c.reasons()).anyMatch(s -> s.contains("lower success bound") && s.contains("< q_min"));
    }

    @Test
    void aq19_failingTheBaselineMarginAloneKeepsItUnqualified() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "all", 1000, 900, 0, 0);
        rows(r, BASE, "all", 1000, 990, 0, 0);
        Adjudication a = run(spec(List.of("all"), 0.80, 0.01, 0.10), r);
        Adjudication.CandidateResult c = a.candidates().get(CHEAP.key());
        assertThat(c.verdict()).isEqualTo(Adjudication.Verdict.REJECTED);
        assertThat(c.reasons()).anyMatch(s -> s.contains("baseline"));
    }

    @Test
    void aq19_theSevereErrorBoundBlocksQualification() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "all", 500, 490, 10, 0);   // every failure severe: 2 %
        rows(r, BASE, "all", 500, 480, 0, 0);
        Adjudication a = run(spec(List.of("all"), 0.90, 0.05, 0.005), r);
        Adjudication.CandidateResult c = a.candidates().get(CHEAP.key());
        assertThat(c.verdict()).isEqualTo(Adjudication.Verdict.REJECTED);
        assertThat(c.reasons()).anyMatch(s -> s.contains("severe"));
    }

    @Test
    void aq20_aFailingSubgroupBlocksAPassingAggregate() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "en", 1000, 990, 0, 0);
        rows(r, CHEAP, "de", 100, 70, 0, 0);
        rows(r, BASE, "en", 1000, 950, 0, 0);
        rows(r, BASE, "de", 100, 90, 0, 0);
        Adjudication a = run(spec(List.of("en", "de"), 0.85, 0.05, 0.05), r);
        assertThat(a.candidates().get(CHEAP.key()).verdict()).isEqualTo(Adjudication.Verdict.REJECTED);
    }

    @Test
    void aq20_anEmptyRequiredSubgroupIsInsufficientNeverAPass() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "en", 2000, 1990, 0, 0);
        rows(r, BASE, "en", 2000, 1900, 0, 0);
        rows(r, BASE, "de", 100, 95, 0, 0);
        // since A1 (17 Oct 2026) a group the candidate never answers is not a comparison at all: refused as unsupported
        Adjudication a = run(spec(List.of("en", "de"), 0.85, 0.05, 0.05), r);
        assertThat(a.status()).isEqualTo(Adjudication.Status.UNSUPPORTED);
        assertThat(a.refusal()).contains("same complete task population");
        // in the frozen cohort with its de labels never arriving, the group is incomplete - never a pass
        rows(r, CHEAP, "de", 100, 0, 0, 100);
        Adjudication.CandidateResult c = run(spec(List.of("en", "de"), 0.85, 0.05, 0.05), r).candidates().get(CHEAP.key());
        assertThat(c.verdict()).isEqualTo(Adjudication.Verdict.INCOMPLETE);
        assertThat(c.groups().get("de").n()).isZero();
    }

    @Test
    void aq21_duplicatedTasksAndDeclaredClustersAreUnsupportedNotCountedAsIndependent() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "all", 100, 99, 0, 0);
        rows(r, BASE, "all", 100, 99, 0, 0);
        r.add(new EvaluationBatch.Row("all-0", "all", CHEAP.model(), CHEAP.modelVersion(), "success", false, null));
        assertThat(run(spec(List.of("all"), 0.8, 0.05, 0.05), r).status()).isEqualTo(Adjudication.Status.UNSUPPORTED);

        List<EvaluationBatch.Row> clustered = new ArrayList<>();
        rows(clustered, BASE, "all", 10, 10, 0, 0);
        clustered.add(new EvaluationBatch.Row("t", "all", CHEAP.model(), CHEAP.modelVersion(), "success", false, "session-1"));
        assertThat(run(spec(List.of("all"), 0.8, 0.05, 0.05), clustered).status()).isEqualTo(Adjudication.Status.UNSUPPORTED);

        EvaluationSpec weighted = new EvaluationSpec(EvaluationSpec.SCHEMA, "p", new EvaluationSpec.Rubric("r", "1"),
                BASE, List.of(CHEAP), List.of("all"), 0.8, 0.05, 0.05, 0.95, EvaluationSpec.METHOD, "weighted",
                null, 30, new EvaluationSpec.Scope(List.of()),
                new EvaluationSpec.Pipeline("group_default", null, List.of(), List.of(), "none"), true, null, null);
        assertThat(Adjudicator.adjudicate(frozen(weighted, r), "s", batch(r), "b").status()).isEqualTo(Adjudication.Status.UNSUPPORTED);
    }

    @Test
    void aq23_malformedNumbersCountsAndCorpusesFailClosed() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "all", 50, 50, 0, 0);
        rows(r, BASE, "all", 50, 50, 0, 0);
        for (double bad : new double[] {Double.NaN, Double.POSITIVE_INFINITY, -0.1, 1.5}) {
            assertThat(run(spec(List.of("all"), bad, 0.05, 0.05), r).status()).isEqualTo(Adjudication.Status.REFUSED);
            assertThat(run(spec(List.of("all"), 0.8, bad, 0.05), r).status()).isEqualTo(Adjudication.Status.REFUSED);
        }
        // v2 membership: a row outside the frozen manifest, and an expected pair left out, are both refused
        EvaluationSpec frozen = frozen(spec(List.of("all"), 0.8, 0.05, 0.05), r);
        List<EvaluationBatch.Row> extra = new ArrayList<>(r);
        extra.add(new EvaluationBatch.Row("not-frozen", "all", CHEAP.model(), CHEAP.modelVersion(), "success", false, null));
        assertThat(Adjudicator.adjudicate(frozen, "s", batch(extra), "b").refusal()).contains("not in the frozen manifest");
        List<EvaluationBatch.Row> dropped = new ArrayList<>(r.subList(1, r.size()));
        assertThat(Adjudicator.adjudicate(frozen, "s", batch(dropped), "b").refusal()).contains("missing from the batch");
        List<EvaluationBatch.Row> foreign = new ArrayList<>(r);
        foreign.add(new EvaluationBatch.Row("x", "all", "other-model", "1", "success", false, null));
        assertThat(run(spec(List.of("all"), 0.8, 0.05, 0.05), foreign).status()).isEqualTo(Adjudication.Status.REFUSED);
        // a success flagged severe is malformed (on a paired task, so the pairing rule is not what refuses it)
        List<EvaluationBatch.Row> badSevere = new ArrayList<>(r);
        badSevere.set(0, new EvaluationBatch.Row("all-0", "all", CHEAP.model(), CHEAP.modelVersion(), "success", true, null));
        assertThat(run(spec(List.of("all"), 0.8, 0.05, 0.05), badSevere).status()).isEqualTo(Adjudication.Status.REFUSED);
    }

    @Test
    void aq24_aSelectedRowWithoutALabelMakesTheCohortIncomplete() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "all", 300, 299, 0, 1);    // one judge timeout
        rows(r, BASE, "all", 300, 290, 0, 0);
        Adjudication.CandidateResult c = run(spec(List.of("all"), 0.8, 0.05, 0.05), r).candidates().get(CHEAP.key());
        assertThat(c.verdict()).isEqualTo(Adjudication.Verdict.INCOMPLETE);
        assertThat(c.groups().get("all").missing()).isEqualTo(1);
        assertThat(c.groups().get("all").successLower()).isNull();   // no bound from an incomplete cohort
    }

    @Test
    void aq18_zeroLabelsCannotPass() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, BASE, "all", 10, 10, 0, 0);
        // a candidate outside the cohort (A1): refused as unsupported, never compared and never a pass
        Adjudication absent = run(spec(List.of("all"), 0.5, 0.5, 0.5), r);
        assertThat(absent.status()).isEqualTo(Adjudication.Status.UNSUPPORTED);
        // inside the cohort with every label missing: incomplete, never a pass
        rows(r, CHEAP, "all", 10, 0, 0, 10);
        Adjudication.CandidateResult c = run(spec(List.of("all"), 0.5, 0.5, 0.5), r).candidates().get(CHEAP.key());
        assertThat(c.verdict()).isEqualTo(Adjudication.Verdict.INCOMPLETE);
    }

    @Test
    void theAdjudicationIsPureTheSameInputsGiveTheSameResult() {
        List<EvaluationBatch.Row> r = new ArrayList<>();
        rows(r, CHEAP, "all", 300, 290, 2, 0);
        rows(r, BASE, "all", 300, 280, 0, 0);
        assertThat(run(spec(List.of("all"), 0.85, 0.05, 0.05), r))
                .isEqualTo(run(spec(List.of("all"), 0.85, 0.05, 0.05), r));
    }
}
