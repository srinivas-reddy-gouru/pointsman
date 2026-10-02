package dev.pointsman.gateway.quality.adjudication;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Adjudicates one sealed batch against one frozen spec. Pure: no clock, no database, no randomness - the same
 * inputs always give the same {@link Adjudication}.
 *
 * <h2>The rule (method {@code clopper-pearson-bonferroni-v1}, design {@code independent})</h2>
 * For G required groups, C candidates and the baseline, the decision uses a FAMILY of m = G x (2C + 1) two-sided
 * exact intervals: per group, each candidate's success rate and severe-error rate, and the baseline's success
 * rate. Each interval is computed at level 1 - alpha/m (Bonferroni), so all m hold simultaneously with
 * probability at least 1 - alpha, whatever the dependence between them (the same tasks answered by several
 * models are fine; the union bound needs no independence ACROSS intervals). Within a cell, rows must be
 * independent: duplicated task ids and declared clusters are refused, not counted.
 *
 * <p>Per candidate and group, with L/U the candidate's success bounds, Lb/Ub the baseline's, S the severe bounds:
 * <ul>
 *   <li>QUALIFIED if L &gt;= q_min, L - Ub &gt;= -delta and S.upper &lt;= severe_max;</li>
 *   <li>REJECTED if U &lt; q_min, or U - Lb &lt; -delta, or S.lower &gt; severe_max (the evidence shows it fails);</li>
 *   <li>INSUFFICIENT otherwise, and when the cell is empty;</li>
 *   <li>INCOMPLETE when any selected row's label is missing: a fixed cohort is complete or it is not evidence.</li>
 * </ul>
 * A candidate's verdict: INCOMPLETE if any cell is, else REJECTED if any cell is, else QUALIFIED only if every cell
 * is, else INSUFFICIENT. Speed and price are not inputs: a cheap model qualifies exactly when its LABELS support it.
 */
public final class Adjudicator {

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._:@/-]{1,128}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private Adjudicator() {
    }

    /** Every reason the spec cannot be registered. Empty = valid. */
    public static List<String> validateSpec(EvaluationSpec s) {
        List<String> errors = new ArrayList<>();
        if (s == null) {
            return List.of("spec is missing");
        }
        if (!EvaluationSpec.SCHEMA.equals(s.schema())) errors.add("schema must be " + EvaluationSpec.SCHEMA);
        if (!token(s.profileId())) errors.add("profile_id is a required token");
        if (s.rubric() == null || !token(s.rubric().id()) || !token(s.rubric().version())) {
            errors.add("rubric.id and rubric.version are required tokens");
        }
        if (!ref(s.baseline())) errors.add("baseline.model and baseline.model_version are required");
        if (s.candidates() == null || s.candidates().isEmpty()) {
            errors.add("at least one candidate is required");
        } else {
            Set<String> seen = new HashSet<>();
            for (EvaluationSpec.ModelRef c : s.candidates()) {
                if (!ref(c)) {
                    errors.add("every candidate needs model and model_version");
                } else if (!seen.add(c.key())) {
                    errors.add("candidate " + c.key() + " is listed twice");
                } else if (ref(s.baseline()) && c.key().equals(s.baseline().key())) {
                    errors.add("the baseline cannot also be a candidate");
                }
            }
        }
        if (s.groups() == null || s.groups().isEmpty()) {
            errors.add("at least one required group is required (use [\"all\"] for an undivided task)");
        } else if (new HashSet<>(s.groups()).size() != s.groups().size() || !s.groups().stream().allMatch(Adjudicator::token)) {
            errors.add("groups must be distinct tokens");
        }
        unit(errors, "q_min", s.qMin(), false, true);
        unit(errors, "delta", s.delta(), true, false);
        unit(errors, "severe_max", s.severeMax(), true, false);
        if (s.confidence() == null || !Double.isFinite(s.confidence()) || s.confidence() < 0.5 || s.confidence() >= 1.0) {
            errors.add("confidence must be a finite value in [0.5, 1)");
        }
        if (!EvaluationSpec.METHOD.equals(s.method())) {
            errors.add("method must be " + EvaluationSpec.METHOD + " (no other inference is supported)");
        }
        if (s.design() != null && !EvaluationSpec.DESIGN_INDEPENDENT.equals(s.design())) {
            errors.add("UNSUPPORTED design '" + s.design() + "': only independent fixed samples are supported; "
                    + "clustered, weighted or sequential designs are refused rather than approximated");
        } else if (s.design() == null) {
            errors.add("design is required");
        }
        if (s.corpusSha256() == null || !SHA256.matcher(s.corpusSha256()).matches()) {
            errors.add("corpus_sha256 must pin the evaluation corpus (64 lowercase hex)");
        }
        if (s.evidenceTtlDays() == null || s.evidenceTtlDays() < 1 || s.evidenceTtlDays() > 365) {
            errors.add("evidence_ttl_days must be in [1, 365]");
        }
        if (s.pipeline() == null || s.pipeline().taskSource() == null
                || !java.util.Set.of("group_default", "hint", "jev").contains(s.pipeline().taskSource())) {
            errors.add("pipeline.task_source must be group_default, hint or jev");
        } else if ("jev".equals(s.pipeline().taskSource()) && !token(s.pipeline().classifier())) {
            errors.add("pipeline.classifier must name the classifier version when task_source is jev");
        }
        if (s.scope() == null || s.scope().orgs() == null) {
            errors.add("scope.orgs is required (an explicit list; empty means an operator corpus with no tenant "
                    + "traffic)");
        }
        return errors;
    }

    public static Adjudication adjudicate(EvaluationSpec spec, String specSha, EvaluationBatch batch, String batchSha) {
        List<String> specErrors = validateSpec(spec);
        if (!specErrors.isEmpty()) {
            boolean unsupported = specErrors.stream().anyMatch(e -> e.startsWith("UNSUPPORTED"));
            return Adjudication.refused(unsupported ? Adjudication.Status.UNSUPPORTED : Adjudication.Status.REFUSED,
                    specSha, batchSha, String.join("; ", specErrors));
        }
        String batchProblem = validateBatch(spec, batch);
        if (batchProblem != null) {
            return Adjudication.refused(batchProblem.startsWith("UNSUPPORTED") ? Adjudication.Status.UNSUPPORTED
                    : Adjudication.Status.REFUSED, specSha, batchSha, batchProblem);
        }

        int groups = spec.groups().size();
        int candidates = spec.candidates().size();
        int family = groups * (2 * candidates + 1);
        double alphaTotal = 1.0 - spec.confidence();
        double alpha = alphaTotal / family;

        Map<String, long[]> counts = new LinkedHashMap<>();   // key model@version|group -> {n, succ, severe, missing}
        for (EvaluationBatch.Row r : batch.rows()) {
            long[] c = counts.computeIfAbsent(r.model() + "@" + r.modelVersion() + "|" + r.group(), k -> new long[4]);
            switch (r.outcome().toLowerCase(Locale.ROOT)) {
                case "success" -> { c[0]++; c[1]++; }
                case "failure" -> { c[0]++; if (Boolean.TRUE.equals(r.severe())) c[2]++; }
                default -> c[3]++;
            }
        }

        Map<String, Adjudication.Cell> baseline = new LinkedHashMap<>();
        for (String g : spec.groups()) {
            long[] c = counts.getOrDefault(spec.baseline().key() + "|" + g, new long[4]);
            List<String> reasons = new ArrayList<>();
            Double lo = null;
            Double hi = null;
            if (c[3] > 0) reasons.add("baseline has " + c[3] + " missing label(s) in group " + g);
            if (c[0] == 0) {
                reasons.add("baseline has no labels in group " + g);
            } else {
                ExactBinomial.Interval i = ExactBinomial.twoSided(c[1], c[0], alpha);
                lo = i.lower();
                hi = i.upper();
            }
            baseline.put(g, new Adjudication.Cell(c[0], c[1], c[2], c[3], lo, hi, null, null, null, reasons));
        }

        Map<String, Adjudication.CandidateResult> results = new LinkedHashMap<>();
        for (EvaluationSpec.ModelRef cand : spec.candidates()) {
            Map<String, Adjudication.Cell> cells = new LinkedHashMap<>();
            for (String g : spec.groups()) {
                cells.put(g, cell(spec, counts.getOrDefault(cand.key() + "|" + g, new long[4]), baseline.get(g), g, alpha));
            }
            results.put(cand.key(), candidate(cells));
        }
        return new Adjudication(Adjudication.SCHEMA, specSha, batchSha, Adjudication.Status.ADJUDICATED, null,
                family, alpha, baseline, results, Boolean.TRUE.equals(spec.illustrative()),
                "Simultaneous coverage >= " + spec.confidence() + " over " + family + " exact intervals for the "
                        + "recorded task distribution and rubric. Not a per-answer guarantee; not evidence for any "
                        + "other model version, rubric, task profile or pipeline."
                        + (Boolean.TRUE.equals(spec.illustrative()) ? " ILLUSTRATIVE spec: not a production threshold." : ""));
    }

    private static Adjudication.Cell cell(EvaluationSpec spec, long[] c, Adjudication.Cell base, String g, double alpha) {
        List<String> reasons = new ArrayList<>();
        if (c[3] > 0) {
            reasons.add(c[3] + " selected row(s) have no label: the fixed cohort is incomplete");
            return new Adjudication.Cell(c[0], c[1], c[2], c[3], null, null, null, null,
                    Adjudication.Verdict.INCOMPLETE, reasons);
        }
        if (base.missing() > 0) {
            reasons.add("the baseline cohort in group " + g + " is incomplete");
            return new Adjudication.Cell(c[0], c[1], c[2], c[3], null, null, null, null,
                    Adjudication.Verdict.INCOMPLETE, reasons);
        }
        if (c[0] == 0) {
            reasons.add("no labels for this candidate in group " + g);
            return new Adjudication.Cell(0, 0, 0, 0, null, null, null, null, Adjudication.Verdict.INSUFFICIENT, reasons);
        }
        ExactBinomial.Interval succ = ExactBinomial.twoSided(c[1], c[0], alpha);
        ExactBinomial.Interval sev = ExactBinomial.twoSided(c[2], c[0], alpha);
        boolean baselineKnown = base.successLower() != null;
        if (!baselineKnown) {
            reasons.add("the baseline has no labels in group " + g + ", so the relative requirement cannot be checked");
        }
        boolean absOk = succ.lower() >= spec.qMin();
        boolean relOk = baselineKnown && succ.lower() - base.successUpper() >= -spec.delta();
        boolean sevOk = sev.upper() <= spec.severeMax();
        boolean absFail = succ.upper() < spec.qMin();
        boolean relFail = baselineKnown && succ.upper() - base.successLower() < -spec.delta();
        boolean sevFail = sev.lower() > spec.severeMax();
        if (!absOk) reasons.add(String.format(Locale.ROOT, "lower success bound %.4f < q_min %.4f", succ.lower(), spec.qMin()));
        if (baselineKnown && !relOk) reasons.add(String.format(Locale.ROOT,
                "lower bound %.4f minus baseline upper %.4f < -delta %.4f", succ.lower(), base.successUpper(), spec.delta()));
        if (!sevOk) reasons.add(String.format(Locale.ROOT, "severe upper bound %.4f > severe_max %.4f", sev.upper(), spec.severeMax()));
        Adjudication.Verdict v = absFail || relFail || sevFail ? Adjudication.Verdict.REJECTED
                : absOk && relOk && sevOk ? Adjudication.Verdict.QUALIFIED : Adjudication.Verdict.INSUFFICIENT;
        if (v == Adjudication.Verdict.REJECTED) {
            if (absFail) reasons.add("upper success bound is below q_min: the evidence shows it fails");
            if (relFail) reasons.add("upper success bound is worse than the baseline's lower bound by more than delta");
            if (sevFail) reasons.add("lower severe-error bound exceeds severe_max");
        }
        return new Adjudication.Cell(c[0], c[1], c[2], 0, succ.lower(), succ.upper(), sev.lower(), sev.upper(), v,
                List.copyOf(reasons));
    }

    private static Adjudication.CandidateResult candidate(Map<String, Adjudication.Cell> cells) {
        List<String> reasons = new ArrayList<>();
        cells.forEach((g, c) -> c.reasons().forEach(r -> reasons.add(g + ": " + r)));
        Adjudication.Verdict v;
        if (cells.values().stream().anyMatch(c -> c.verdict() == Adjudication.Verdict.INCOMPLETE)) {
            v = Adjudication.Verdict.INCOMPLETE;
        } else if (cells.values().stream().anyMatch(c -> c.verdict() == Adjudication.Verdict.REJECTED)) {
            v = Adjudication.Verdict.REJECTED;
        } else if (cells.values().stream().allMatch(c -> c.verdict() == Adjudication.Verdict.QUALIFIED)) {
            v = Adjudication.Verdict.QUALIFIED;
        } else {
            v = Adjudication.Verdict.INSUFFICIENT;
        }
        return new Adjudication.CandidateResult(v, cells, List.copyOf(reasons));
    }

    /** Null when the batch is valid for this spec, else the refusal (prefixed UNSUPPORTED where applicable). */
    static String validateBatch(EvaluationSpec spec, EvaluationBatch b) {
        if (b == null || !EvaluationBatch.SCHEMA.equals(b.schema())) {
            return "batch schema must be " + EvaluationBatch.SCHEMA;
        }
        if (b.rows() == null || b.declaredRows() == null || b.declaredRows() != b.rows().size()) {
            return "declared_rows does not match the number of rows (count mismatch)";
        }
        if (b.corpusSha256() == null || !b.corpusSha256().equals(spec.corpusSha256())) {
            return "the batch's corpus_sha256 differs from the spec's pinned corpus (altered or substituted corpus)";
        }
        Set<String> models = new LinkedHashSet<>();
        models.add(spec.baseline().key());
        spec.candidates().forEach(c -> models.add(c.key()));
        Set<String> groups = new HashSet<>(spec.groups());
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (EvaluationBatch.Row r : b.rows()) {
            i++;
            if (r == null || !token(r.taskId()) || r.model() == null || r.modelVersion() == null || r.outcome() == null) {
                return "row " + i + " is incomplete (task_id, model, model_version and outcome are required)";
            }
            if (!models.contains(r.model() + "@" + r.modelVersion())) {
                return "row " + i + " names a model/version outside the spec (" + r.model() + "@" + r.modelVersion() + ")";
            }
            if (r.group() == null || !groups.contains(r.group())) {
                return "row " + i + " names a group outside the spec's required groups";
            }
            String outcome = r.outcome().toLowerCase(Locale.ROOT);
            if (!outcome.equals("success") && !outcome.equals("failure") && !outcome.equals("missing")) {
                return "row " + i + ": outcome must be success, failure or missing";
            }
            if (Boolean.TRUE.equals(r.severe()) && !outcome.equals("failure")) {
                return "row " + i + ": severe applies only to a failure";
            }
            if (r.cluster() != null) {
                return "UNSUPPORTED: row " + i + " declares a cluster; correlated observations are not counted as "
                        + "independent and no clustered method is implemented";
            }
            if (!seen.add(r.model() + "@" + r.modelVersion() + "|" + r.taskId())) {
                return "UNSUPPORTED: task " + r.taskId() + " appears twice for " + r.model() + "@" + r.modelVersion()
                        + "; duplicated tasks are not independent observations";
            }
        }
        return null;
    }

    private static boolean token(String s) {
        return s != null && TOKEN.matcher(s).matches();
    }

    private static boolean ref(EvaluationSpec.ModelRef r) {
        return r != null && token(r.model()) && token(r.modelVersion());
    }

    private static void unit(List<String> errors, String name, Double v, boolean zeroOk, boolean oneOk) {
        if (v == null || !Double.isFinite(v) || v < 0.0 || v > 1.0 || (!zeroOk && v == 0.0) || (!oneOk && v == 1.0)) {
            errors.add(name + " must be a finite value in " + (zeroOk ? "[0" : "(0") + ", 1" + (oneOk ? "]" : ")"));
        }
    }
}
