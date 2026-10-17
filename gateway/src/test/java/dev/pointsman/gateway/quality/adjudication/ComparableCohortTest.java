package dev.pointsman.gateway.quality.adjudication;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Comparable qualification evidence (audit of 17 October 2026, items A1 and A6), ported from the audit's
 * QualificationProbe to the candidate's API.
 *
 * <p>A1: the baseline and each candidate must be judged on the SAME complete frozen task population in every required
 * group. A candidate evaluated only on easy tasks, disjoint populations, baseline-only or candidate-only tasks and partial
 * overlap are refused as an unsupported design, never intersected or counted. A6: the corpus identity is the
 * order-independent membership (with content when declared); the ordered list is a separate execution identity; the
 * v2 hash every stored epoch carries is unchanged.
 */
class ComparableCohortTest {

    static EvaluationSpec spec(List<EvaluationSpec.ManifestTask> tasks) {
        return spec(EvaluationSpec.SCHEMA, tasks, List.of("all"));
    }

    static EvaluationSpec spec(String schema, List<EvaluationSpec.ManifestTask> tasks, List<String> groups) {
        return new EvaluationSpec(schema, "probe", new EvaluationSpec.Rubric("correct", "1"),
                new EvaluationSpec.ModelRef("baseline", "1"), List.of(new EvaluationSpec.ModelRef("candidate", "1")),
                groups, .90, .05, .01, .95, EvaluationSpec.METHOD, EvaluationSpec.DESIGN_INDEPENDENT,
                null, 30, new EvaluationSpec.Scope(List.of()),
                new EvaluationSpec.Pipeline("group_default", null, List.of(), List.of(), "none"), false,
                new EvaluationSpec.Manifest(tasks), null);
    }

    static Adjudication adjudicate(EvaluationSpec s, List<EvaluationBatch.Row> rows) {
        return Adjudicator.adjudicate(s, "probe", new EvaluationBatch(EvaluationBatch.SCHEMA, s.derivedCorpus(),
                rows.size(), rows), "probe");
    }

    static void assertRefusedAsUnpaired(Adjudication result) {
        assertThat(result.status()).isEqualTo(Adjudication.Status.UNSUPPORTED);
        assertThat(result.refusal()).contains("same complete task population");
        assertThat(result.candidates() == null ? List.of() : result.candidates().values()).allSatisfy(c ->
                assertThat(((Adjudication.CandidateResult) c).verdict()).isNotEqualTo(Adjudication.Verdict.QUALIFIED));
    }

    // ── A1 ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    void a1_disjointCohortsNeverQualify() {
        List<EvaluationSpec.ManifestTask> tasks = new ArrayList<>();
        List<EvaluationBatch.Row> rows = new ArrayList<>();
        for (String model : List.of("baseline", "candidate")) {
            for (int i = 0; i < 1000; i++) {
                String id = model + "-" + i;
                tasks.add(new EvaluationSpec.ManifestTask(id, "all", List.of(model)));
                rows.add(new EvaluationBatch.Row(id, "all", model, "1", "success", false, null));
            }
        }
        assertRefusedAsUnpaired(adjudicate(spec(tasks), rows));
    }

    @Test
    void a1_aCandidateEvaluatedOnlyOnTheEasySubsetNeverQualifiesForTheProfile() {
        List<EvaluationSpec.ManifestTask> tasks = new ArrayList<>();
        List<EvaluationBatch.Row> rows = new ArrayList<>();
        // 1,000 easy tasks answered by both; 1,000 hard tasks answered only by the baseline (enough tasks that the
        // severe-error bound is not what refuses it - only the missing comparability may)
        for (int i = 0; i < 2000; i++) {
            boolean easy = i < 1000;
            String id = (easy ? "easy-" : "hard-") + i;
            tasks.add(new EvaluationSpec.ManifestTask(id, "all", easy ? List.of("baseline", "candidate") : List.of("baseline")));
            rows.add(new EvaluationBatch.Row(id, "all", "baseline", "1", easy || i % 2 == 0 ? "success" : "failure", false, null));
            if (easy) {
                rows.add(new EvaluationBatch.Row(id, "all", "candidate", "1", "success", false, null));
            }
        }
        assertRefusedAsUnpaired(adjudicate(spec(tasks), rows));
    }

    @Test
    void a1_candidateOnlyTasksAndPartialOverlapInOneGroupAreRefusedToo() {
        List<EvaluationSpec.ManifestTask> tasks = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            tasks.add(new EvaluationSpec.ManifestTask("both-" + i, "a", null));
            tasks.add(new EvaluationSpec.ManifestTask("both-b-" + i, "b", null));
        }
        tasks.add(new EvaluationSpec.ManifestTask("cand-only", "b", List.of("candidate")));
        assertThat(Adjudicator.validateSpec(spec(EvaluationSpec.SCHEMA, tasks, List.of("a", "b"))))
                .anySatisfy(e -> assertThat(e).startsWith("UNSUPPORTED design: manifest task cand-only"));
    }

    @Test
    void a1_aCompleteMatchedCohortStillQualifiesUnderTheStrictChecks() {
        List<EvaluationSpec.ManifestTask> tasks = new ArrayList<>();
        List<EvaluationBatch.Row> rows = new ArrayList<>();
        for (String g : List.of("a", "b")) {
            for (int i = 0; i < 800; i++) {   // enough that the exact severe-error bound clears 1% at zero severe
                String id = g + "-" + i;
                tasks.add(new EvaluationSpec.ManifestTask(id, g, null, sha(id)));
                for (String model : List.of("baseline", "candidate")) {
                    rows.add(new EvaluationBatch.Row(id, g, model, "1", "success", false, null));
                }
            }
        }
        EvaluationSpec s = spec(EvaluationSpec.SCHEMA, tasks, List.of("a", "b"));
        assertThat(Adjudicator.validateSpec(s)).isEmpty();
        Adjudication result = adjudicate(s, rows);
        assertThat(result.candidates().get("candidate@1").verdict()).isEqualTo(Adjudication.Verdict.QUALIFIED);
        assertThat(result.statement()).doesNotContain("binds task ids only");
    }

    @Test
    void a1_aMissingRowADuplicateRowAndAWrongModelVersionAreRefusedNotCounted() {
        List<EvaluationSpec.ManifestTask> tasks = new ArrayList<>();
        List<EvaluationBatch.Row> rows = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(new EvaluationSpec.ManifestTask("t-" + i, "all", null));
            for (String model : List.of("baseline", "candidate")) {
                rows.add(new EvaluationBatch.Row("t-" + i, "all", model, "1", "success", false, null));
            }
        }
        EvaluationSpec s = spec(tasks);
        List<EvaluationBatch.Row> missing = new ArrayList<>(rows.subList(1, rows.size()));
        List<EvaluationBatch.Row> duplicate = new ArrayList<>(rows);
        duplicate.add(rows.get(0));
        List<EvaluationBatch.Row> otherVersion = new ArrayList<>(rows);
        otherVersion.set(1, new EvaluationBatch.Row("t-0", "all", "candidate", "2", "success", false, null));
        for (List<EvaluationBatch.Row> bad : List.of(missing, duplicate, otherVersion)) {
            assertThat(adjudicate(s, bad).status()).isNotEqualTo(Adjudication.Status.ADJUDICATED);
        }
    }

    @Test
    void a1_aStoredLegacyCohortThatWasUnpairedIsNamedSoPromotionCanRefuseIt() {
        List<EvaluationSpec.ManifestTask> tasks = List.of(new EvaluationSpec.ManifestTask("x", "all", List.of("baseline")),
                new EvaluationSpec.ManifestTask("y", "all", null));
        assertThat(Adjudicator.unpairedTasks(spec(EvaluationSpec.SCHEMA_V2, tasks, List.of("all"))))
                .containsExactly("x");
    }

    // ── A6 ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    void a6_theSameMembershipInAnotherOrderIsTheSameCorpus() {
        List<EvaluationSpec.ManifestTask> tasks = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            tasks.add(new EvaluationSpec.ManifestTask("t-" + i, "all", null));
        }
        List<EvaluationSpec.ManifestTask> reversed = new ArrayList<>(tasks);
        Collections.reverse(reversed);
        assertThat(spec(reversed).derivedCorpus()).isEqualTo(spec(tasks).derivedCorpus());
        assertThat(spec(reversed).executionIdentity()).as("order is its own identity")
                .isNotEqualTo(spec(tasks).executionIdentity());
        // a model subset listed in another order is the same membership too
        EvaluationSpec ab = spec(List.of(new EvaluationSpec.ManifestTask("t", "all", List.of("baseline", "candidate"))));
        EvaluationSpec ba = spec(List.of(new EvaluationSpec.ManifestTask("t", "all", List.of("candidate", "baseline"))));
        assertThat(ab.corpusIdentity()).isEqualTo(ba.corpusIdentity());
    }

    @Test
    void a6_everyRealChangeIsADifferentCorpus() {
        EvaluationSpec base = spec(EvaluationSpec.SCHEMA, List.of(new EvaluationSpec.ManifestTask("t1", "a", null, sha("one")),
                new EvaluationSpec.ManifestTask("t2", "b", null, sha("two"))), List.of("a", "b"));
        List<EvaluationSpec> changed = List.of(
                spec(EvaluationSpec.SCHEMA, List.of(new EvaluationSpec.ManifestTask("t1", "a", null, sha("one")),
                        new EvaluationSpec.ManifestTask("t3", "b", null, sha("two"))), List.of("a", "b")),   // task id
                spec(EvaluationSpec.SCHEMA, List.of(new EvaluationSpec.ManifestTask("t1", "b", null, sha("one")),
                        new EvaluationSpec.ManifestTask("t2", "a", null, sha("two"))), List.of("a", "b")),   // group
                spec(EvaluationSpec.SCHEMA, List.of(new EvaluationSpec.ManifestTask("t1", "a", List.of("baseline"), sha("one")),
                        new EvaluationSpec.ManifestTask("t2", "b", null, sha("two"))), List.of("a", "b")),   // models
                spec(EvaluationSpec.SCHEMA, List.of(new EvaluationSpec.ManifestTask("t1", "a", null, sha("ONE")),
                        new EvaluationSpec.ManifestTask("t2", "b", null, sha("two"))), List.of("a", "b")));  // content
        for (EvaluationSpec c : changed) {
            assertThat(c.corpusIdentity()).isNotEqualTo(base.corpusIdentity());
        }
        assertThat(base.contentBound()).isTrue();
    }

    @Test
    void a6_duplicateTaskIdsAreRefusedNeverFolded() {
        List<EvaluationSpec.ManifestTask> tasks = List.of(new EvaluationSpec.ManifestTask("t", "all", null),
                new EvaluationSpec.ManifestTask("t", "all", null));
        assertThat(Adjudicator.validateSpec(spec(tasks))).contains("manifest task ids must be distinct tokens");
    }

    @Test
    void a6_aStoredV2HashIsExactlyWhatItAlwaysWas() {
        List<EvaluationSpec.ManifestTask> tasks = List.of(new EvaluationSpec.ManifestTask("t-1", "all", null),
                new EvaluationSpec.ManifestTask("t-2", "all", List.of("baseline", "candidate")));
        EvaluationSpec v2 = spec(EvaluationSpec.SCHEMA_V2, tasks, List.of("all"));
        // the pre-17-Oct derivation, restated: sha256("manifest/v1", canonical(manifest)) over the ORDERED list
        String legacy = dev.pointsman.gateway.quality.EvidenceKeys.sha256("manifest/v1",
                QualityEpochService.canonical(new EvaluationSpec.Manifest(tasks)));
        assertThat(v2.derivedCorpus()).isEqualTo(legacy);
        assertThat(QualityEpochService.canonical(new EvaluationSpec.Manifest(tasks)))
                .as("an absent content hash adds no bytes to the stored canonical form")
                .doesNotContain("content_sha256");
        assertThat(v2.corpusIdentity()).as("and its canonical identity is the v3 one")
                .isEqualTo(spec(tasks).derivedCorpus());
        assertThat(Adjudicator.validateSpec(v2)).as("a stored v2 spec still adjudicates").isEmpty();
    }

    @Test
    void a6_withoutContentHashesTheVerdictSaysOnlyIdsAreBound() {
        List<EvaluationSpec.ManifestTask> tasks = new ArrayList<>();
        List<EvaluationBatch.Row> rows = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            tasks.add(new EvaluationSpec.ManifestTask("t-" + i, "all", null));
            for (String model : List.of("baseline", "candidate")) {
                rows.add(new EvaluationBatch.Row("t-" + i, "all", model, "1", "success", false, null));
            }
        }
        assertThat(adjudicate(spec(tasks), rows).statement()).contains("binds task ids only");
    }

    static String sha(String s) {
        return dev.pointsman.gateway.quality.EvidenceKeys.sha256("content", s);
    }
}
