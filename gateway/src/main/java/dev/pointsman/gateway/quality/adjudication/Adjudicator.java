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
 * is, else INSUFFICIENT. Price is never an input: a cheap model qualifies exactly when its LABELS support it.
 *
 * <h2>Optional latency gate</h2>
 * A spec declaring {@code latency} adds exact two-sided ORDER-STATISTIC intervals to the family: one per candidate,
 * plus one for the baseline when the gate is relative (each model's labelled rows pooled across groups), so
 * m = G x (2C + 1) + C (+ 1) and every interval, binomial or quantile, is at level 1 - alpha/m: the simultaneous
 * guarantee is unchanged. With U/L the candidate's bounds on its {@code quantile} latency and Lb/Ub the baseline's: a
 * candidate that would otherwise qualify stays QUALIFIED only if U &lt;= ratio_max x Lb (when declared) and
 * U &lt;= max_ms (when declared), and becomes REJECTED if L &gt; ratio_max x Ub or L &gt; max_ms (otherwise
 * INSUFFICIENT). Latency only ever removes a qualification; it never creates one.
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
        if (EvaluationSpec.SCHEMA_V1.equals(s.schema())) {
            errors.add("spec " + EvaluationSpec.SCHEMA_V1 + " is no longer accepted: its corpus hash is self-declared "
                    + "and its membership cannot be verified (stored v1 epochs stay readable and never promote); use "
                    + EvaluationSpec.SCHEMA + " with a manifest or an audit_window");
            return errors;
        }
        if (!s.isV2()) errors.add("schema must be " + EvaluationSpec.SCHEMA);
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
        frame(s, errors);
        String derived = s.derivedCorpus();
        if (s.corpusSha256() != null && (!SHA256.matcher(s.corpusSha256()).matches() || !s.corpusSha256().equals(derived))) {
            errors.add("corpus_sha256 differs from the server-derived identity of the spec's manifest or window ("
                    + derived + "); it is checked, never trusted - omit it or restate the derived value");
        }
        if (s.evidenceTtlDays() == null || s.evidenceTtlDays() < 1 || s.evidenceTtlDays() > 365) {
            errors.add("evidence_ttl_days must be in [1, 365]");
        }
        if (s.pipeline() == null || s.pipeline().taskSource() == null
                || !java.util.Set.of("group_default", "hint", "jev").contains(s.pipeline().taskSource())) {
            errors.add("pipeline.task_source must be group_default, hint or jev");
        } else {
            if ("jev".equals(s.pipeline().taskSource()) && !token(s.pipeline().classifier())) {
                errors.add("pipeline.classifier must name the classifier version when task_source is jev");
            }
            if (s.pipeline().taskTypes() == null || !s.pipeline().taskTypes().stream().allMatch(Adjudicator::token)) {
                errors.add("pipeline.task_types is required: the task labels that select this profile ([] when none)");
            }
            if (s.pipeline().baselineFallbacks() == null || !s.pipeline().baselineFallbacks().stream().allMatch(Adjudicator::token)) {
                errors.add("pipeline.baseline_fallbacks is required: the evaluated baseline's declared fallbacks ([] when none)");
            }
            if (s.pipeline().cascade() == null || s.pipeline().cascade().isBlank() || s.pipeline().cascade().length() > 512) {
                errors.add("pipeline.cascade is required: \"none\", or the cascade verifier the evaluated answers passed");
            }
        }
        if (s.latency() != null) {
            EvaluationSpec.Latency l = s.latency();
            if (l.quantile() == null || !Double.isFinite(l.quantile()) || l.quantile() < 0.5 || l.quantile() > 0.99) {
                errors.add("latency.quantile must be a finite value in [0.5, 0.99]");
            }
            if (l.ratioMax() == null && l.maxMs() == null) {
                errors.add("latency needs ratio_max (relative to the baseline), max_ms (an absolute SLO) or both");
            }
            if (l.ratioMax() != null && (!Double.isFinite(l.ratioMax()) || l.ratioMax() <= 0.0 || l.ratioMax() > 100.0)) {
                errors.add("latency.ratio_max must be a finite value in (0, 100]");
            }
            if (l.maxMs() != null && (!Double.isFinite(l.maxMs()) || l.maxMs() <= 0.0 || l.maxMs() > 3_600_000.0)) {
                errors.add("latency.max_ms must be a finite value in (0, 3600000]");
            }
            if (s.auditWindow() != null) {
                errors.add("a latency gate needs a manifest: in an audit window routing chose which model answered "
                        + "which request, so the two latency populations are not comparable");
            }
        }
        if (s.scope() == null || s.scope().orgs() == null) {
            errors.add("scope.orgs is required (an explicit list; empty means an operator corpus with no tenant "
                    + "traffic)");
        }
        return errors;
    }

    /**
     * Exactly one sampling frame. A MANIFEST names every expected task, its group and (optionally) its model subset;
     * an AUDIT WINDOW is a preregistered live interval scoped to named organizations.
     */
    private static void frame(EvaluationSpec s, List<String> errors) {
        if ((s.manifest() == null) == (s.auditWindow() == null)) {
            errors.add("exactly one of manifest (an offline cohort) or audit_window (a live window) is required");
            return;
        }
        Set<String> modelNames = new HashSet<>();
        if (ref(s.baseline())) modelNames.add(s.baseline().model());
        if (s.candidates() != null) s.candidates().stream().filter(Adjudicator::ref).forEach(c -> modelNames.add(c.model()));
        if (s.manifest() != null) {
            List<EvaluationSpec.ManifestTask> tasks = s.manifest().tasks();
            if (tasks == null || tasks.isEmpty()) {
                errors.add("manifest.tasks must list the expected tasks");
                return;
            }
            Set<String> ids = new HashSet<>();
            Set<String> covered = new HashSet<>();
            for (EvaluationSpec.ManifestTask t : tasks) {
                if (t == null || !token(t.taskId()) || !ids.add(t.taskId())) {
                    errors.add("manifest task ids must be distinct tokens");
                    return;
                }
                if (t.group() == null || s.groups() == null || !s.groups().contains(t.group())) {
                    errors.add("manifest task " + t.taskId() + " names a group outside the spec's required groups");
                    return;
                }
                if (t.models() != null && (t.models().isEmpty() || !modelNames.containsAll(t.models()))) {
                    errors.add("manifest task " + t.taskId() + " lists models outside the spec (or none)");
                    return;
                }
                if (t.models() != null && !t.models().containsAll(modelNames)) {
                    // A1 (audit of 17 Oct 2026): qualification compares the baseline and each candidate on the SAME
                    // complete frozen task population in every group. A task some compared model never answers makes
                    // the two cohorts different populations (a candidate on the easy half, a baseline on all of it),
                    // and nothing here certifies independently randomised populations - so it is refused, never
                    // intersected away or counted as an approximate comparison.
                    errors.add("UNSUPPORTED design: manifest task " + t.taskId() + " is not answered by every compared "
                            + "model (" + String.join(", ", modelNames.stream().sorted().toList()) + "); qualification "
                            + "compares the baseline and each candidate on the same complete task population in every "
                            + "group, and an unpaired, partial or disjoint cohort is refused");
                    return;
                }
                if (t.contentSha256() != null && !SHA256.matcher(t.contentSha256()).matches()) {
                    errors.add("manifest task " + t.taskId() + ": content_sha256 must be 64 lowercase hex digits");
                    return;
                }
                covered.add(t.group());
            }
            if (s.groups() != null && !covered.containsAll(s.groups())) {
                errors.add("every required group needs at least one manifest task (an empty group cannot vanish)");
            }
        } else {
            EvaluationSpec.AuditWindow w = s.auditWindow();
            try {
                if (!w.fromInstant().isBefore(w.toInstant())) {
                    errors.add("audit_window.from must be before audit_window.to");
                }
            } catch (RuntimeException e) {
                errors.add("audit_window.from and audit_window.to must be ISO-8601 instants");
            }
            if (!List.of("all").equals(s.groups())) {
                errors.add("an audit window carries no subgroup labels; its groups must be [\"all\"]");
            }
            if (s.scope() != null && s.scope().orgs() != null && s.scope().orgs().isEmpty()) {
                errors.add("an audit window samples tenant traffic: scope.orgs must name the organizations it covers");
            }
            if (modelNames.size() != 1 + (s.candidates() == null ? 0 : s.candidates().size())) {
                errors.add("an audit window cannot tell two versions of one model name apart: one version per model");
            }
        }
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
        EvaluationSpec.Latency gate = spec.latency();
        int family = groups * (2 * candidates + 1)
                + (gate == null ? 0 : candidates + (gate.ratioMax() != null ? 1 : 0));
        double alphaTotal = 1.0 - spec.confidence();
        double alpha = alphaTotal / family;

        Map<String, long[]> counts = new LinkedHashMap<>();   // key model@version|group -> {n, succ, severe, missing}
        Map<String, List<Double>> latencies = new LinkedHashMap<>();   // model@version -> labelled rows' latency_ms
        for (EvaluationBatch.Row r : batch.rows()) {
            if (gate != null && !"missing".equals(r.outcome().toLowerCase(Locale.ROOT))) {
                latencies.computeIfAbsent(r.model() + "@" + r.modelVersion(), k -> new ArrayList<>()).add(r.latencyMs());
            }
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
        Map<String, Adjudication.LatencyBound> latency = null;
        if (gate != null) {
            latency = new LinkedHashMap<>();
            Adjudication.LatencyBound base = gate.ratioMax() == null ? null
                    : latencyBound(latencies.get(spec.baseline().key()), gate.quantile(), alpha);
            if (base != null) {
                latency.put(spec.baseline().key(), base);
            }
            for (EvaluationSpec.ModelRef cand : spec.candidates()) {
                Adjudication.LatencyBound b = latencyBound(latencies.get(cand.key()), gate.quantile(), alpha);
                latency.put(cand.key(), b);
                results.put(cand.key(), gated(results.get(cand.key()), b, base, gate));
            }
        }
        return new Adjudication(Adjudication.SCHEMA, specSha, batchSha, Adjudication.Status.ADJUDICATED, null,
                family, alpha, baseline, results, Boolean.TRUE.equals(spec.illustrative()),
                "Simultaneous coverage >= " + spec.confidence() + " over " + family + " exact intervals for the "
                        + "recorded task distribution and rubric. Not a per-answer guarantee; not evidence for any "
                        + "other model version, rubric, task profile or pipeline."
                        + (gate == null ? "" : " Latency gate: p" + stripZeros(gate.quantile() * 100)
                                + (gate.ratioMax() == null ? "" : String.format(Locale.ROOT, " within %.4fx the baseline's",
                                        gate.ratioMax()))
                                + (gate.ratioMax() != null && gate.maxMs() != null ? " and" : "")
                                + (gate.maxMs() == null ? "" : " at most " + stripZeros(gate.maxMs()) + " ms")
                                + ", by exact order-statistic bounds in the same family.")
                        + (spec.manifest() != null && !spec.contentBound()
                                ? " The corpus identity binds task ids only (no content hashes declared): equal ids do "
                                + "not prove the models saw equal prompts." : "")
                        + (Boolean.TRUE.equals(spec.illustrative()) ? " ILLUSTRATIVE spec: not a production threshold." : ""),
                latency == null ? null : java.util.Collections.unmodifiableMap(latency));
    }

    private static String stripZeros(double v) {
        return java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    private static Adjudication.LatencyBound latencyBound(List<Double> ms, double quantile, double alpha) {
        if (ms == null || ms.isEmpty()) {
            return new Adjudication.LatencyBound(0, quantile, null, null);
        }
        OrderStatistic.Interval i = OrderStatistic.twoSided(ms.stream().mapToDouble(Double::doubleValue).toArray(),
                quantile, alpha);
        return new Adjudication.LatencyBound(i.n(), quantile, i.lower(), i.upper());
    }

    /** The latency gate applied to a candidate's label verdict: it can only remove a qualification, never add one. */
    private static Adjudication.CandidateResult gated(Adjudication.CandidateResult r, Adjudication.LatencyBound c,
                                                      Adjudication.LatencyBound base, EvaluationSpec.Latency gate) {
        List<String> reasons = new ArrayList<>(r.reasons());
        String p = "p" + stripZeros(gate.quantile() * 100);
        boolean ok = true;
        boolean fail = false;
        if (gate.ratioMax() != null) {
            double ratio = gate.ratioMax();
            boolean relOk = c.upperMs() != null && base.lowerMs() != null && c.upperMs() <= ratio * base.lowerMs();
            boolean relFail = c.lowerMs() != null && base.upperMs() != null && c.lowerMs() > ratio * base.upperMs();
            if (!relOk) {
                reasons.add(c.upperMs() == null || base.lowerMs() == null
                        ? "latency: too few labelled rows to bound the " + p + " latency"
                        : String.format(Locale.ROOT, "latency: upper %s bound %.1f ms > %.4f x baseline lower bound %.1f ms",
                                p, c.upperMs(), ratio, base.lowerMs()));
            }
            if (relFail) {
                reasons.add(String.format(Locale.ROOT, "latency: lower %s bound %.1f ms > %.4f x baseline upper bound "
                        + "%.1f ms: the evidence shows it is too slow", p, c.lowerMs(), ratio, base.upperMs()));
            }
            ok = relOk;
            fail = relFail;
        }
        if (gate.maxMs() != null) {
            double slo = gate.maxMs();
            boolean absOk = c.upperMs() != null && c.upperMs() <= slo;
            boolean absFail = c.lowerMs() != null && c.lowerMs() > slo;
            if (!absOk) {
                reasons.add(c.upperMs() == null ? "latency: too few labelled rows to bound the " + p + " latency"
                        : String.format(Locale.ROOT, "latency: upper %s bound %.1f ms > max_ms %s", p, c.upperMs(),
                                stripZeros(slo)));
            }
            if (absFail) {
                reasons.add(String.format(Locale.ROOT, "latency: lower %s bound %.1f ms > max_ms %s: the evidence shows "
                        + "it is too slow", p, c.lowerMs(), stripZeros(slo)));
            }
            ok = ok && absOk;
            fail = fail || absFail;
        }
        Adjudication.Verdict v = r.verdict();
        if (v != Adjudication.Verdict.INCOMPLETE) {
            if (fail) {
                v = Adjudication.Verdict.REJECTED;
            } else if (v == Adjudication.Verdict.QUALIFIED && !ok) {
                v = Adjudication.Verdict.INSUFFICIENT;
            }
        }
        return new Adjudication.CandidateResult(v, r.groups(), List.copyOf(reasons));
    }

    /**
     * An AUDIT WINDOW is observational: routing chose which model answered which request (cheapest qualified first,
     * the baseline otherwise), so the candidate and baseline cells hold DIFFERENT task populations and the relative
     * test compares them without a common task distribution. This keeps every count, bound and REJECTED/INCOMPLETE
     * verdict (an absolute failure is still a failure) and turns QUALIFIED into INSUFFICIENT with the reason. The
     * interval arithmetic is untouched. Qualification comes from a frozen manifest where every model answers the
     * same tasks.
     */
    /**
     * The manifest tasks of a STORED spec that some compared model does not answer (A1). A spec registered before the
     * pairing rule could carry them and was adjudicated anyway; its verdict stays readable, and this lets promotion
     * refuse it (the safe compatibility rule) rather than accept it as newly verified.
     */
    public static List<String> unpairedTasks(EvaluationSpec s) {
        if (s == null || s.manifest() == null || s.manifest().tasks() == null) {
            return List.of();
        }
        Set<String> modelNames = new HashSet<>();
        if (ref(s.baseline())) modelNames.add(s.baseline().model());
        if (s.candidates() != null) s.candidates().stream().filter(Adjudicator::ref).forEach(c -> modelNames.add(c.model()));
        return s.manifest().tasks().stream()
                .filter(t -> t != null && t.models() != null && !t.models().containsAll(modelNames))
                .map(EvaluationSpec.ManifestTask::taskId).toList();
    }

    public static Adjudication observational(Adjudication a) {
        if (a.status() != Adjudication.Status.ADJUDICATED) {
            return a;
        }
        String why = "observational audit window: candidate and baseline answered different, route-selected task "
                + "populations, so the relative comparison is unsupported and this window cannot qualify";
        Map<String, Adjudication.CandidateResult> out = new LinkedHashMap<>();
        a.candidates().forEach((k, c) -> {
            if (c.verdict() != Adjudication.Verdict.QUALIFIED) {
                out.put(k, c);
                return;
            }
            List<String> reasons = new ArrayList<>(c.reasons());
            reasons.add(why);
            out.put(k, new Adjudication.CandidateResult(Adjudication.Verdict.INSUFFICIENT, c.groups(), List.copyOf(reasons)));
        });
        return new Adjudication(a.schema(), a.specSha256(), a.batchSha256(), a.status(), a.refusal(), a.familySize(),
                a.alphaPerInterval(), a.baseline(), out, a.illustrative(), a.statement() + " " + why + ".", a.latency());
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
        if (b.rows() == null) {
            return "rows are required";
        }
        Map<String, EvaluationSpec.ManifestTask> manifest = new LinkedHashMap<>();
        if (spec.manifest() != null) {
            spec.manifest().tasks().forEach(t -> manifest.put(t.taskId(), t));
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
            if (spec.latency() != null && !outcome.equals("missing")
                    && (r.latencyMs() == null || !Double.isFinite(r.latencyMs()) || r.latencyMs() < 0.0)) {
                return "row " + i + ": latency_ms (a finite, non-negative end-to-end latency) is required on every "
                        + "labelled row when the spec declares a latency gate";
            }
            if (r.cluster() != null) {
                return "UNSUPPORTED: row " + i + " declares a cluster; correlated observations are not counted as "
                        + "independent and no clustered method is implemented";
            }
            if (!seen.add(r.model() + "@" + r.modelVersion() + "|" + r.taskId())) {
                return "UNSUPPORTED: task " + r.taskId() + " appears twice for " + r.model() + "@" + r.modelVersion()
                        + "; duplicated tasks are not independent observations";
            }
            if (spec.manifest() != null) {
                EvaluationSpec.ManifestTask t = manifest.get(r.taskId());
                if (t == null) {
                    return "row " + i + ": task " + r.taskId() + " is not in the frozen manifest";
                }
                if (!t.group().equals(r.group())) {
                    return "row " + i + ": task " + r.taskId() + " belongs to group " + t.group() + " in the manifest, not "
                            + r.group();
                }
                if (!spec.expectedKeys(t).contains(r.model() + "@" + r.modelVersion())) {
                    return "row " + i + ": " + r.model() + "@" + r.modelVersion() + " is not expected for task " + r.taskId();
                }
            }
        }
        if (spec.manifest() != null) {
            List<String> absent = new ArrayList<>();
            for (EvaluationSpec.ManifestTask t : spec.manifest().tasks()) {
                for (String key : spec.expectedKeys(t)) {
                    if (!seen.contains(key + "|" + t.taskId())) {
                        absent.add(t.taskId() + "/" + key);
                    }
                }
            }
            if (!absent.isEmpty()) {
                return absent.size() + " expected (task, model) pair(s) are missing from the batch (first: "
                        + absent.get(0) + "); send outcome \"missing\" for an absent label - an omitted row is not "
                        + "an absent failure";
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
