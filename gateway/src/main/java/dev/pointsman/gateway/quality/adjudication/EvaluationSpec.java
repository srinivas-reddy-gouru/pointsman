package dev.pointsman.gateway.quality.adjudication;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * A FROZEN evaluation specification, registered (and hashed) before any batch is seen. Everything the verdict
 * depends on is here: the task profile and rubric, the baseline, the candidates, the required subgroups, the
 * absolute threshold, the accepted degradation against the baseline, the severe-error ceiling, the confidence
 * level, the interval method and the sampling design. Changing any of it is a NEW spec and a new epoch; the old
 * epoch and its verdict stay as they were.
 *
 * <p>No field has a default. A production threshold must be declared for the task, not inherited.
 *
 * <h2>v2 (review 07, R3/R4): the cohort and the pipeline are frozen, not described</h2>
 * A v2 spec carries EXACTLY ONE sampling frame: an inline {@link Manifest} of the expected (task, group, models)
 * membership, or a preregistered {@link AuditWindow} that must open after registration. {@code corpus_sha256} is
 * derived by the server from that frame ({@link #derivedCorpus}); a caller may restate it, and a restatement that
 * differs is refused - it is checked, never trusted. The pipeline names everything the gateway controls about how a
 * task reached the model ({@link EvaluationPipeline}). A v1 spec (self-declared corpus hash, no membership) can no
 * longer be registered; stored v1 epochs stay readable and never promote.
 */
public record EvaluationSpec(
        @JsonProperty("schema") String schema,
        @JsonProperty("profile_id") String profileId,
        @JsonProperty("rubric") Rubric rubric,
        @JsonProperty("baseline") ModelRef baseline,
        @JsonProperty("candidates") List<ModelRef> candidates,
        @JsonProperty("groups") List<String> groups,
        @JsonProperty("q_min") Double qMin,
        @JsonProperty("delta") Double delta,
        @JsonProperty("severe_max") Double severeMax,
        @JsonProperty("confidence") Double confidence,
        @JsonProperty("method") String method,
        @JsonProperty("design") String design,
        @JsonProperty("corpus_sha256") String corpusSha256,
        @JsonProperty("evidence_ttl_days") Integer evidenceTtlDays,
        @JsonProperty("scope") Scope scope,
        @JsonProperty("pipeline") Pipeline pipeline,
        @JsonProperty("illustrative") Boolean illustrative,
        @JsonProperty("manifest") Manifest manifest,
        @JsonProperty("audit_window") AuditWindow auditWindow,
        @JsonProperty("latency") @com.fasterxml.jackson.annotation.JsonInclude(
                com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Latency latency) {

    /** Without a latency gate: the spec as it was before the gate existed (same canonical bytes, same hash). */
    public EvaluationSpec(String schema, String profileId, Rubric rubric, ModelRef baseline, List<ModelRef> candidates,
                          List<String> groups, Double qMin, Double delta, Double severeMax, Double confidence,
                          String method, String design, String corpusSha256, Integer evidenceTtlDays, Scope scope,
                          Pipeline pipeline, Boolean illustrative, Manifest manifest, AuditWindow auditWindow) {
        this(schema, profileId, rubric, baseline, candidates, groups, qMin, delta, severeMax, confidence, method, design,
                corpusSha256, evidenceTtlDays, scope, pipeline, illustrative, manifest, auditWindow, null);
    }

    /**
     * v3 (accountable-bandit campaign, 17 Oct 2026, audit A6): {@code corpus_sha256} is the ORDER-INDEPENDENT canonical
     * identity of the manifest's membership ({@link #corpusIdentity}) - the same tasks in another order are the same
     * corpus, so a reordered manifest is not a fresh look. The ordered list is a separate {@link #executionIdentity}.
     */
    public static final String SCHEMA = "pointsman.quality-eval-spec/v3";
    /** The v2 schema: its stored {@code corpus_sha256} is the ordered {@code manifest/v1} hash, kept unchanged and
     *  readable (stored v2 epochs adjudicate and promote under the same checks); new registrations use v3. */
    public static final String SCHEMA_V2 = "pointsman.quality-eval-spec/v2";
    /** The pre-repair schema: readable, never registrable, never promotable. */
    public static final String SCHEMA_V1 = "pointsman.quality-eval-spec/v1";
    public static final String METHOD = "clopper-pearson-bonferroni-v1";
    public static final String DESIGN_INDEPENDENT = "independent";

    /**
     * An optional tail-latency GATE (absent = latency is not an input, as before), relative, absolute or both. With
     * {@code ratio_max} a candidate qualifies only if the upper confidence bound of its {@code quantile} end-to-end
     * latency is at most {@code ratio_max} times the lower bound of the baseline's, on the same frozen manifest, and is
     * REJECTED when its lower bound already exceeds {@code ratio_max} times the baseline's upper bound. With
     * {@code max_ms} (an absolute SLO for the surface) the upper bound must be at most {@code max_ms}, and a lower bound
     * above it rejects. A gate, never a reward term: reward-weighted latency did
     * not move a bandit off a slow model (adaptive-q1, T120), a qualification boundary does. Every labelled row then
     * carries {@code latency_ms}.
     */
    public record Latency(@JsonProperty("quantile") Double quantile,
                          @JsonProperty("ratio_max") @com.fasterxml.jackson.annotation.JsonInclude(
                                  com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Double ratioMax,
                          @JsonProperty("max_ms") @com.fasterxml.jackson.annotation.JsonInclude(
                                  com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Double maxMs) {

        /** Relative only. */
        public Latency(Double quantile, Double ratioMax) {
            this(quantile, ratioMax, null);
        }
    }

    public record Rubric(@JsonProperty("id") String id, @JsonProperty("version") String version) {
    }

    public record ModelRef(@JsonProperty("model") String model, @JsonProperty("model_version") String modelVersion) {
        public String key() {
            return model + "@" + modelVersion;
        }
    }

    /**
     * Whose traffic the evidence came from. {@code orgs} empty = an operator corpus containing no tenant traffic,
     * usable by any profile. Non-empty = evidence derived from those organizations' traffic, usable only by a
     * profile restricted to a subset of them: there is no implicit cross-tenant pooling.
     */
    public record Scope(@JsonProperty("orgs") List<String> orgs) {
    }

    /**
     * How tasks reached the models during the evaluation. A policy profile may use this epoch only when its own
     * pipeline is the same: evidence gathered with perfect task labels does not certify a pipeline whose task comes
     * from a classifier that can be wrong.
     */
    public record Pipeline(@JsonProperty("task_source") String taskSource,
                           @JsonProperty("classifier") String classifier,
                           @JsonProperty("task_types") List<String> taskTypes,
                           @JsonProperty("baseline_fallbacks") List<String> baselineFallbacks,
                           @JsonProperty("cascade") String cascade) {
    }

    /**
     * The expected membership of an offline evaluation. Every listed task is answered by every spec model unless the
     * task names its own {@code models} subset (model names; each model's expected sample is then explicit). A batch
     * must contain exactly these (task, model) pairs - a failure, a timeout and a missing label are all rows.
     */
    public record Manifest(@JsonProperty("tasks") List<ManifestTask> tasks) {
    }

    /**
     * @param contentSha256 the SHA-256 of the task's content (prompt, inputs, reference) as evaluated - optional; when
     *                      present it is part of the corpus identity, so two manifests naming the same task id over
     *                      different content are different corpora. Absent, the identity binds task ids alone and the
     *                      adjudication says so: an id does not prove two evaluations saw the same prompt.
     */
    public record ManifestTask(@JsonProperty("task_id") String taskId, @JsonProperty("group") String group,
                               @JsonProperty("models") List<String> models,
                               @JsonProperty("content_sha256") @com.fasterxml.jackson.annotation.JsonInclude(
                                       com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               String contentSha256) {

        /** No content binding (every manifest written before 17 Oct 2026; same canonical bytes). */
        public ManifestTask(String taskId, String group, List<String> models) {
            this(taskId, group, models, null);
        }
    }

    /** A live audit window [from, to), registered before it opens. Its frame is the audit lane's own selections. */
    public record AuditWindow(@JsonProperty("from") String from, @JsonProperty("to") String to) {
        @com.fasterxml.jackson.annotation.JsonIgnore
        public java.time.Instant fromInstant() {
            return java.time.Instant.parse(from);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        public java.time.Instant toInstant() {
            return java.time.Instant.parse(to);
        }
    }

    /** Whether the spec carries a verified sampling frame (v2 or v3): its membership was frozen and checked. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isV2() {
        return SCHEMA.equals(schema) || SCHEMA_V2.equals(schema);
    }

    /** The models a manifest task expects, as model@version keys. */
    public java.util.List<String> expectedKeys(ManifestTask t) {
        java.util.List<ModelRef> all = new java.util.ArrayList<>();
        all.add(baseline);
        all.addAll(candidates);
        return all.stream().filter(r -> t.models() == null || t.models().contains(r.model())).map(ModelRef::key).toList();
    }

    /**
     * The server's {@code corpus_sha256} for this spec's frame, by its schema's derivation: v3 the canonical
     * order-independent {@link #corpusIdentity}; v2 the ordered {@code manifest/v1} hash, unchanged so every stored v2
     * epoch keeps its identity. Null when the spec has no frame.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String derivedCorpus() {
        if (manifest != null) {
            return SCHEMA_V2.equals(schema)
                    ? dev.pointsman.gateway.quality.EvidenceKeys.sha256("manifest/v1", QualityEpochService.canonical(manifest))
                    : corpusIdentity();
        }
        if (auditWindow != null && auditWindow.from() != null && auditWindow.to() != null) {
            return dev.pointsman.gateway.quality.EvidenceKeys.sha256("audit-window/v2", String.valueOf(profileId),
                    auditWindow.from(), auditWindow.to());
        }
        return null;
    }

    /**
     * The CANONICAL corpus identity ({@code corpus/v2}, audit A6) of any spec, whatever its schema: the SET of manifest
     * entries - task id, group, the model set and the content hash when declared - sorted by task id. Order-independent
     * by construction, so the same membership in another order is the same corpus (and a repeated look); every semantic
     * change - a task, a group, a model, a content hash - is a different one. Duplicate ids are refused at validation,
     * never folded. An audit window's identity is its own (window, profile).
     *
     * <p>The model set is canonical too (gateway review, 17 Oct 2026): absent, every compared model listed, the same
     * listed in another order or with a repeat - all mean "every compared model" (the only population A1 accepts) and
     * are one spelling, {@code "*"}; otherwise the distinct sorted set (a stored legacy unpaired cohort). Before, the
     * spellings hashed apart, and re-registering an adjudicated corpus under another one counted no look.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String corpusIdentity() {
        if (manifest == null || manifest.tasks() == null) {
            return auditWindow == null ? null : derivedCorpusOfWindow();
        }
        java.util.Set<String> compared = new java.util.TreeSet<>();
        if (baseline != null && baseline.model() != null) {
            compared.add(baseline.model());
        }
        if (candidates != null) {
            candidates.stream().filter(c -> c != null && c.model() != null).forEach(c -> compared.add(c.model()));
        }
        java.util.List<java.util.Map<String, Object>> entries = new java.util.ArrayList<>();
        for (ManifestTask t : manifest.tasks()) {
            if (t == null) {
                continue;
            }
            java.util.Map<String, Object> e = new java.util.TreeMap<>();
            e.put("task_id", t.taskId());
            e.put("group", t.group());
            java.util.Set<String> listed = t.models() == null ? null : t.models().stream()
                    .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
            e.put("models", listed == null || listed.equals(compared) ? "*" : java.util.List.copyOf(listed));
            if (t.contentSha256() != null) {
                e.put("content_sha256", t.contentSha256());
            }
            entries.add(e);
        }
        entries.sort(java.util.Comparator.comparing(e -> String.valueOf(e.get("task_id"))));
        return dev.pointsman.gateway.quality.EvidenceKeys.sha256("corpus/v2", QualityEpochService.canonical(entries));
    }

    private String derivedCorpusOfWindow() {
        return dev.pointsman.gateway.quality.EvidenceKeys.sha256("audit-window/v2", String.valueOf(profileId),
                auditWindow.from(), auditWindow.to());
    }

    /**
     * The ORDERED execution identity ({@code execution-order/v1}): the manifest's task ids in the order given. Equal
     * corpora can differ here, which matters where order affects an adaptive learner; it never decides comparability.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String executionIdentity() {
        if (manifest == null || manifest.tasks() == null) {
            return null;
        }
        return dev.pointsman.gateway.quality.EvidenceKeys.sha256("execution-order/v1", QualityEpochService.canonical(
                manifest.tasks().stream().map(t -> t == null ? null : t.taskId()).toList()));
    }

    /** Whether every manifest task binds its content hash (the corpus identity then proves equal prompts). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean contentBound() {
        return manifest != null && manifest.tasks() != null && !manifest.tasks().isEmpty()
                && manifest.tasks().stream().allMatch(t -> t != null && t.contentSha256() != null);
    }
}
