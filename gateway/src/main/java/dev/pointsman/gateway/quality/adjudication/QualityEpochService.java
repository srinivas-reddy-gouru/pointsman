package dev.pointsman.gateway.quality.adjudication;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.pointsman.gateway.quality.EvidenceKeys;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.QualityRefusal;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Registers frozen evaluation specs and adjudicates exactly one sealed batch per registered epoch. Every result -
 * qualified, rejected, insufficient, incomplete, refused or unsupported - is stored and stays readable.
 *
 * <p>Hashes are over CANONICAL JSON (sorted keys), so formatting cannot make a changed spec look new or an
 * unchanged one look changed. The batch hash is over its rows in a canonical order, so reordering rows cannot
 * disguise a resubmitted batch either.
 */
@Service
public class QualityEpochService {

    /** Strict on input: an unknown field in a spec or batch is a typo or an attempt, never silently ignored. */
    public static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .findAndAddModules()
            .build();

    private final QualityEpochRepository epochs;
    private final QualityProperties props;
    private final AdminAuditor auditor;
    private dev.pointsman.gateway.quality.audit.QualityAuditJobRepository auditJobs;
    private dev.pointsman.gateway.quality.QualityEventRepository events;
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    public QualityEpochService(QualityEpochRepository epochs, QualityProperties props, AdminAuditor auditor) {
        this.epochs = epochs;
        this.props = props;
        this.auditor = auditor;
    }

    /** The live registry, read to CAPTURE each evaluated model's identity at registration and to re-check it at
     *  adjudication. Absent (a fixture that only adjudicates legacy shapes) = registration refuses. */
    private java.util.function.Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> registry;

    public void setRegistry(java.util.function.Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> registry) {
        this.registry = registry;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setModelRegistry(dev.pointsman.gateway.registry.ModelRegistry modelRegistry) {
        this.registry = modelRegistry::snapshot;
    }

    /** The spec's size bound: a manifest is the cohort, so it is bounded with the batch, not with a policy. */
    static final int MAX_SPEC_BYTES = 4 * 1024 * 1024;

    /** Each evaluated model@version key mapped to its registry digest as captured at registration; empty for legacy. */
    public Map<String, String> evaluatedIdentity(QualityEpoch epoch) {
        if (epoch.getEvaluatedIdentity() == null) {
            return Map.of();
        }
        try {
            return STRICT.readValue(epoch.getEvaluatedIdentity(),
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.TreeMap<String, String>>() { });
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("evaluated identity of epoch " + epoch.getId() + " is malformed", e);
        }
    }

    /** The CURRENT registry digest of every spec model; a model missing from the registry maps to "absent". */
    private Map<String, String> currentIdentity(EvaluationSpec spec) {
        if (registry == null) {
            throw new QualityRefusal(503, "registry_unavailable", "the model registry is not available to capture the "
                    + "evaluated identity");
        }
        dev.pointsman.gateway.registry.RegistrySnapshot snap = registry.get();
        Map<String, String> out = new java.util.TreeMap<>();
        List<EvaluationSpec.ModelRef> all = new ArrayList<>();
        all.add(spec.baseline());
        all.addAll(spec.candidates());
        for (EvaluationSpec.ModelRef r : all) {
            out.put(r.key(), dev.pointsman.gateway.quality.policy.RegistryDigests.of(snap == null ? null : snap.entry(r.model())));
        }
        return out;
    }

    /** Finalization runs in its OWN transaction so a lost race (an optimistic-lock failure at commit) can be turned
     *  into a defined conflict outside it. Absent in in-memory fixtures: they run without a transaction. */
    private org.springframework.transaction.support.TransactionTemplate tx;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTransactions(org.springframework.transaction.PlatformTransactionManager manager) {
        this.tx = new org.springframework.transaction.support.TransactionTemplate(manager);
    }

    /** TEST SEAM (review 10, C3): runs after a finalization has read its REGISTERED epoch and before it writes, so a
     *  test can hold two finalizations at exactly the window the race needs. A no-op in production. */
    private volatile Runnable finalizationProbe = () -> { };

    public void setFinalizationProbe(Runnable probe) {
        this.finalizationProbe = probe == null ? () -> { } : probe;
    }

    /**
     * The ONE finalization of an epoch, atomic. The epoch is re-read inside its own transaction, must still be
     * REGISTERED, and is written under the optimistic lock; a concurrent finalization that read the same REGISTERED
     * state fails at commit, rolls back (its audit record with it) and is answered with the same defined conflict as
     * a sequential second submission: 409 epoch_already_adjudicated, saying whether the batch matched the recorded
     * one. Upload and audit sealing both come through here.
     */
    private QualityEpoch finalizeOnce(UUID epochId, java.util.function.Function<QualityEpoch, QualityEpoch> work,
                                      String batchShaOrNull) {
        java.util.function.Supplier<QualityEpoch> body = () -> {
            QualityEpoch epoch = epochs.findById(epochId)
                    .orElseThrow(() -> new QualityRefusal(404, "epoch_not_found", "no such epoch"));
            if (epoch.getStatus() != QualityEpoch.Status.REGISTERED) {
                throw alreadyAdjudicated(epoch, batchShaOrNull);
            }
            finalizationProbe.run();
            return work.apply(epoch);
        };
        if (tx == null) {
            return body.get();
        }
        try {
            return tx.execute(s -> body.get());
        } catch (org.springframework.dao.OptimisticLockingFailureException lost) {
            QualityEpoch winner = epochs.findById(epochId).orElseThrow();
            throw alreadyAdjudicated(winner, batchShaOrNull);
        }
    }

    private static QualityRefusal alreadyAdjudicated(QualityEpoch epoch, String batchShaOrNull) {
        boolean same = batchShaOrNull != null && batchShaOrNull.equals(epoch.getBatchSha256());
        return new QualityRefusal(409, "epoch_already_adjudicated", "this epoch already has its one adjudication"
                + (batchShaOrNull == null ? "" : " (same_batch=" + same + ")")
                + "; register a new spec (a new epoch) to evaluate again - the recorded result stays");
    }

    /** The audit-window sealing collaborators; setter-injected so unit fixtures that only adjudicate stay small. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setAuditSources(dev.pointsman.gateway.quality.audit.QualityAuditJobRepository auditJobs,
                                dev.pointsman.gateway.quality.QualityEventRepository events,
                                org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.auditJobs = auditJobs;
        this.events = events;
        this.jdbc = jdbc;
    }

    /**
     * The derived corpus identity of an AUDIT WINDOW, as a v2 spec computes it from its own {@code audit_window}
     * ({@link EvaluationSpec#derivedCorpus}). Informational: the server derives it at registration, which must also
     * precede the window's opening.
     */
    public static String auditWindowCorpus(String profileId, java.time.Instant from, java.time.Instant to) {
        return EvidenceKeys.sha256("audit-window/v2", profileId, from.toString(), to.toString());
    }

    /**
     * Seal the audit-lane selections of [from, to) as this epoch's ONE batch and adjudicate it. Every selected job is a
     * row; its outcome is the decision's derived TRUSTED label for the spec's rubric, or {@code missing} (no label, a
     * conflict, a judge-only label, an expired job) - so an unlabelled selection makes the cohort INCOMPLETE instead of
     * vanishing. A window with any DROPPED selection is refused: the pre-specified sample is not what was recorded.
     */
    public QualityEpoch sealAuditWindow(UUID epochId, java.time.Instant from, java.time.Instant to, String actor) {
        return finalizeOnce(epochId, epoch -> seal(epoch, from, to, actor), null);
    }

    private QualityEpoch seal(QualityEpoch epoch, java.time.Instant from, java.time.Instant to, String actor) {
        EvaluationSpec spec = parse(epoch.getSpec(), EvaluationSpec.class, "spec_malformed");
        if (!spec.isV2() || spec.auditWindow() == null || epoch.getEvaluatedIdentity() == null) {
            throw new QualityRefusal(422, "spec_unsupported", "this epoch is not a preregistered v2 audit window "
                    + "(a v1 window's corpus hash could be computed after the window was seen)");
        }
        java.time.Instant wFrom = spec.auditWindow().fromInstant();
        java.time.Instant wTo = spec.auditWindow().toInstant();
        if ((from != null && !from.equals(wFrom)) || (to != null && !to.equals(wTo))) {
            throw new QualityRefusal(409, "window_mismatch", "the window to seal is the registered one: [" + wFrom + ", "
                    + wTo + ")");
        }
        if (!epoch.getRegisteredAt().isBefore(wFrom)) {
            throw new QualityRefusal(409, "window_not_preregistered", "the epoch was registered after its window opened");
        }
        if (!wTo.isBefore(java.time.Instant.now())) {
            throw new QualityRefusal(409, "window_open", "the window has not closed yet; labels may still arrive");
        }
        Long drops = jdbc.queryForObject("SELECT COALESCE(SUM(dropped), 0) FROM quality_audit_drops WHERE profile_id = ? "
                        + "AND hour_start >= ? AND hour_start < ?", Long.class, spec.profileId(),
                java.sql.Timestamp.from(wFrom.truncatedTo(java.time.temporal.ChronoUnit.HOURS)), java.sql.Timestamp.from(wTo));
        if (drops != null && drops > 0) {
            throw new QualityRefusal(409, "audit_window_incomplete", drops + " audit selection(s) in this window were "
                    + "dropped under load; the recorded sample is not the pre-specified one");
        }
        Map<String, EvaluationSpec.ModelRef> refOf = new LinkedHashMap<>();
        refOf.put(spec.baseline().model(), spec.baseline());
        spec.candidates().forEach(c -> refOf.put(c.model(), c));
        Map<String, String> evaluated = evaluatedIdentity(epoch);
        String pipeline = EvaluationPipeline.of(spec);
        java.util.Set<String> scope = new java.util.HashSet<>(spec.scope().orgs());
        var page = org.springframework.data.domain.PageRequest.of(0, props.maxBatchRows() + 1);
        var selected = auditJobs.findByProfileIdAndSelectedAtGreaterThanEqualAndSelectedAtLessThanOrderBySelectedAtAsc(
                spec.profileId(), wFrom, wTo, page);
        if (selected.size() > props.maxBatchRows()) {
            throw new QualityRefusal(413, "batch_too_large", "the window holds more selections than max-batch-rows");
        }
        List<EvaluationBatch.Row> rows = new ArrayList<>();
        int outOfScope = 0;
        int otherModels = 0;
        for (var job : selected) {
            // R5: the preregistered frame is the spec's organizations; others' selections are outside it (counted).
            if (!scope.contains(job.getOrgId().toString())) {
                outOfScope++;
                continue;
            }
            EvaluationSpec.ModelRef ref = refOf.get(job.getServedModel());
            if (ref == null) {
                otherModels++;
                continue;
            }
            // R5: credit a row to a model@version only when what SERVED it is the identity that was evaluated, through
            // the pipeline that was evaluated. A mismatch is a mixed cohort: refused, never relabelled.
            if (job.getServedRegistryDigest() == null || job.getServingPipeline() == null) {
                throw new QualityRefusal(409, "legacy_selection", "selection " + job.getId() + " predates served-"
                        + "provenance capture; this window cannot be sealed");
            }
            if (!job.getServedRegistryDigest().equals(evaluated.get(ref.key()))) {
                throw new QualityRefusal(409, "served_identity_mismatch", "selection " + job.getId() + " was served by a "
                        + "registry identity of " + ref.model() + " other than the one evaluated as " + ref.key()
                        + " (an alias that moved during the window); split the window or re-register");
            }
            if (!job.getServingPipeline().equals(pipeline)) {
                throw new QualityRefusal(409, "served_pipeline_mismatch", "selection " + job.getId() + " was served "
                        + "through a different pipeline than the spec evaluates; split the window or re-register");
            }
            var label = dev.pointsman.gateway.quality.QualityLabels.derive(
                            events.findByOrgIdAndDecisionIdOrderByIdAsc(job.getOrgId(), job.getDecisionId())).stream()
                    .filter(l -> l.namespace() == dev.pointsman.gateway.quality.QualitySource.Namespace.TRUSTED
                            && l.rubricId().equals(spec.rubric().id()) && l.rubricVersion().equals(spec.rubric().version()))
                    .findFirst();
            String outcome = label.map(l -> switch (l.verdict()) {
                case SUCCESS -> "success";
                case FAILURE -> "failure";
                case CONFLICT -> "missing";
            }).orElse("missing");
            rows.add(new EvaluationBatch.Row(job.getId().toString(), "all", ref.model(), ref.modelVersion(), outcome,
                    label.map(l -> l.severe() && "failure".equals(outcome)).orElse(false), null));
        }
        EvaluationBatch batch = new EvaluationBatch(EvaluationBatch.SCHEMA, spec.corpusSha256(), rows.size(), rows);
        QualityEpoch done = adjudicateBatch(epoch, spec, batch, actor, true);
        auditor.record("quality.epoch.seal_audit_window", "QUALITY_EPOCH", epoch.getId(), Map.of(
                "from", wFrom.toString(), "to", wTo.toString(), "selected", selected.size(), "rows", rows.size(),
                "excluded_out_of_scope", outOfScope, "excluded_other_models", otherModels));
        return done;
    }

    public record Registered(QualityEpoch epoch, boolean created) {
    }

    @Transactional
    public Registered register(String specJson, String actor) {
        if (specJson == null || specJson.length() > MAX_SPEC_BYTES) {
            throw new QualityRefusal(400, "spec_too_large", "the spec is missing or larger than 4 MiB");
        }
        EvaluationSpec spec = parse(specJson, EvaluationSpec.class, "spec_malformed");
        if (spec != null && EvaluationSpec.SCHEMA_V2.equals(spec.schema())) {
            // A6: a v2 corpus identity is the ORDERED manifest hash, so a reordered manifest would read as a new corpus.
            // Stored v2 epochs stay readable, adjudicable and promotable; new registrations use v3's canonical identity.
            throw new QualityRefusal(400, "spec_schema_superseded", EvaluationSpec.SCHEMA_V2 + " is no longer "
                    + "registrable: use " + EvaluationSpec.SCHEMA + " (corpus_sha256 is the order-independent identity of "
                    + "the manifest's membership); stored v2 epochs keep their identities");
        }
        List<String> errors = Adjudicator.validateSpec(spec);
        if (!errors.isEmpty()) {
            throw new QualityRefusal(errors.stream().anyMatch(e -> e.startsWith("UNSUPPORTED")) ? 422 : 400,
                    errors.stream().anyMatch(e -> e.startsWith("UNSUPPORTED")) ? "spec_unsupported" : "spec_invalid",
                    String.join("; ", errors));
        }
        if (spec.manifest() != null) {
            long expected = spec.manifest().tasks().stream().mapToLong(t -> spec.expectedKeys(t).size()).sum();
            if (expected > props.maxBatchRows()) {
                throw new QualityRefusal(413, "batch_too_large", "the manifest expects " + expected + " rows, more than "
                        + "pointsman.quality.max-batch-rows (" + props.maxBatchRows() + ")");
            }
        }
        // The canonical form records the DERIVED corpus identity, whatever the caller restated (it was checked equal).
        EvaluationSpec stored = new EvaluationSpec(spec.schema(), spec.profileId(), spec.rubric(), spec.baseline(),
                spec.candidates(), spec.groups(), spec.qMin(), spec.delta(), spec.severeMax(), spec.confidence(),
                spec.method(), spec.design(), spec.derivedCorpus(), spec.evidenceTtlDays(), spec.scope(), spec.pipeline(),
                spec.illustrative(), spec.manifest(), spec.auditWindow(), spec.latency());
        String canonical = canonical(stored);
        String sha = EvidenceKeys.sha256("quality-eval-spec", canonical);
        var existing = epochs.findBySpecSha256(sha);
        if (existing.isPresent()) {
            return new Registered(existing.get(), false);
        }
        // R3: a live window is a preregistered frame only if it is registered BEFORE it opens; registered later, its
        // outcomes may already have been seen.
        if (spec.auditWindow() != null && !spec.auditWindow().fromInstant().isAfter(java.time.Instant.now())) {
            throw new QualityRefusal(409, "window_already_open", "audit_window.from must be after registration: a "
                    + "window registered once it has opened may already have been looked at");
        }
        // R4: capture what each evaluated model IS now, before any batch exists. Every model must be in the registry:
        // an identity that cannot be captured cannot be compared at promotion.
        Map<String, String> identity = currentIdentity(spec);
        List<String> absent = identity.entrySet().stream()
                .filter(e -> dev.pointsman.gateway.quality.policy.RegistryDigests.ABSENT.equals(e.getValue()))
                .map(Map.Entry::getKey).toList();
        if (!absent.isEmpty()) {
            throw new QualityRefusal(422, "model_not_in_registry", "register these models before evaluating them, so their "
                    + "identity can be captured: " + absent);
        }
        long looks = adjudicatedLooks(spec);
        QualityEpoch epoch = epochs.save(new QualityEpoch(spec.profileId(), canonical, sha, stored.corpusSha256(),
                Boolean.TRUE.equals(spec.illustrative()), looks > 0, (int) Math.min(Integer.MAX_VALUE, looks), actor,
                canonical(identity)));
        auditor.record("quality.epoch.register", "QUALITY_EPOCH", epoch.getId(), Map.of(
                "profile_id", spec.profileId(), "spec_sha256", sha, "respecified_after_look", looks > 0));
        return new Registered(epoch, true);
    }

    /**
     * Repeated looks at the SAME corpus (A6): adjudicated epochs of this profile whose canonical, order-independent
     * corpus identity equals this spec's - computed from every stored spec, whatever its schema, so neither reordering
     * a manifest nor restating it under another schema version makes an already-seen corpus a fresh one.
     */
    private long adjudicatedLooks(EvaluationSpec spec) {
        String identity = spec.corpusIdentity();
        if (identity == null) {
            return 0;
        }
        long[] looks = {0};
        forEachAdjudicated(spec.profileId(), e -> {
            if (identity.equals(parse(e.getSpec(), EvaluationSpec.class, "spec_malformed").corpusIdentity())) {
                looks[0]++;
            }
        });
        return looks[0];
    }

    /**
     * Repeated looks counted at PROMOTION (gateway review, 17 Oct 2026): another epoch of this profile on the same
     * canonical corpus that was adjudicated BEFORE this one. Registration counts only the looks that had happened by
     * then, so a corpus registered twice (reordered, or with other thresholds) before either was adjudicated escaped it;
     * whichever of the two is adjudicated second is a second look whatever order they registered in, and only the first
     * can promote. Empty when this epoch is the first look (or is not adjudicated).
     */
    public java.util.Optional<UUID> earlierLook(QualityEpoch epoch) {
        if (epoch.getStatus() != QualityEpoch.Status.ADJUDICATED || epoch.getAdjudicatedAt() == null) {
            return java.util.Optional.empty();
        }
        String identity = spec(epoch).corpusIdentity();
        if (identity == null) {
            return java.util.Optional.empty();
        }
        UUID[] found = {null};
        forEachAdjudicated(epoch.getProfileId(), e -> {
            if (found[0] == null && !e.getId().equals(epoch.getId()) && e.getAdjudicatedAt() != null
                    && adjudicatedBefore(e, epoch)
                    && identity.equals(parse(e.getSpec(), EvaluationSpec.class, "spec_malformed").corpusIdentity())) {
                found[0] = e.getId();
            }
        });
        return java.util.Optional.ofNullable(found[0]);
    }

    private static boolean adjudicatedBefore(QualityEpoch a, QualityEpoch b) {
        int c = a.getAdjudicatedAt().compareTo(b.getAdjudicatedAt());
        if (c == 0) {
            c = a.getRegisteredAt().compareTo(b.getRegisteredAt());
        }
        return c != 0 ? c < 0 : a.getId().compareTo(b.getId()) < 0;
    }

    /** Every ADJUDICATED epoch of a profile, in keyset pages by id: none skipped or read twice while others change. */
    private void forEachAdjudicated(String profileId, java.util.function.Consumer<QualityEpoch> each) {
        UUID after = new UUID(0L, 0L);
        while (true) {
            List<QualityEpoch> batch = epochs.findTop200ByProfileIdAndStatusAndIdGreaterThanOrderByIdAsc(profileId,
                    QualityEpoch.Status.ADJUDICATED, after);
            batch.forEach(each);
            if (batch.size() < 200) {
                return;
            }
            after = batch.get(batch.size() - 1).getId();
        }
    }

    public QualityEpoch adjudicate(UUID epochId, String batchJson, String actor) {
        EvaluationBatch batch = parse(batchJson, EvaluationBatch.class, "batch_malformed");
        if (batch.rows() != null && batch.rows().size() > props.maxBatchRows()) {
            throw new QualityRefusal(413, "batch_too_large", "the batch exceeds pointsman.quality.max-batch-rows ("
                    + props.maxBatchRows() + ")");
        }
        return finalizeOnce(epochId, epoch -> {
            EvaluationSpec spec = parse(epoch.getSpec(), EvaluationSpec.class, "spec_malformed");
            if (spec.auditWindow() != null) {
                throw new QualityRefusal(409, "audit_window_sealed_not_uploaded", "an audit-window epoch is adjudicated "
                        + "by sealing its own selections, never by an uploaded batch");
            }
            return adjudicateBatch(epoch, spec, batch, actor);
        }, batchSha(batch));
    }

    private QualityEpoch adjudicateBatch(QualityEpoch epoch, EvaluationSpec spec, EvaluationBatch batch, String actor) {
        return adjudicateBatch(epoch, spec, batch, actor, false);
    }

    private QualityEpoch adjudicateBatch(QualityEpoch epoch, EvaluationSpec spec, EvaluationBatch batch, String actor,
                                         boolean observational) {
        String batchSha = batchSha(batch);
        Adjudication result = Adjudicator.adjudicate(spec, epoch.getSpecSha256(), batch, batchSha);
        // R4: the registry must still say what it said at registration. A row that moved while the evaluation ran
        // leaves the batch describing an identity the epoch can no longer name.
        if (result.status() == Adjudication.Status.ADJUDICATED) {
            Map<String, String> evaluated = evaluatedIdentity(epoch);
            Map<String, String> now = currentIdentity(spec);
            List<String> moved = now.keySet().stream().filter(k -> !now.get(k).equals(evaluated.get(k))).toList();
            if (evaluated.isEmpty() || !moved.isEmpty()) {
                result = Adjudication.refused(Adjudication.Status.REFUSED, epoch.getSpecSha256(), batchSha,
                        "the registry identity of " + (evaluated.isEmpty() ? "every model (none captured)" : moved)
                                + " changed between registration and this batch; the evaluated identity is not current");
            } else if (observational) {
                result = Adjudicator.observational(result);
            }
        }
        String json;
        try {
            json = STRICT.writeValueAsString(result);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("adjudication result could not be serialised", e);
        }
        epoch.adjudicated(batchSha, json, result.status().name(), actor);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("profile_id", epoch.getProfileId());
        detail.put("status", result.status().name());
        result.candidates().forEach((k, v) -> detail.put(k, v.verdict().name()));
        auditor.record("quality.epoch.adjudicate", "QUALITY_EPOCH", epoch.getId(), detail);
        return epochs.save(epoch);
    }

    public Adjudication result(QualityEpoch epoch) {
        return epoch.getResult() == null ? null : parse(epoch.getResult(), Adjudication.class, "result_malformed");
    }

    public EvaluationSpec spec(QualityEpoch epoch) {
        return parse(epoch.getSpec(), EvaluationSpec.class, "spec_malformed");
    }

    static String batchSha(EvaluationBatch batch) {
        List<EvaluationBatch.Row> rows = new ArrayList<>(batch.rows() == null ? List.of() : batch.rows());
        rows.sort(Comparator.comparing((EvaluationBatch.Row r) -> String.valueOf(r.model()))
                .thenComparing(r -> String.valueOf(r.modelVersion()))
                .thenComparing(r -> String.valueOf(r.taskId()))
                .thenComparing(r -> String.valueOf(r.group()))
                .thenComparing(r -> String.valueOf(r.outcome())));
        return EvidenceKeys.sha256("quality-eval-batch", String.valueOf(batch.corpusSha256()),
                canonical(new EvaluationBatch(batch.schema(), batch.corpusSha256(), batch.declaredRows(), rows)));
    }

    /** Plain maps and lists, serialised with every map's keys sorted: one spelling per meaning. */
    public static String canonical(Object value) {
        try {
            return STRICT.writeValueAsString(STRICT.convertValue(value, Object.class));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static <T> T parse(String json, Class<T> type, String code) {
        if (json == null || json.isBlank()) {
            throw new QualityRefusal(400, code, type.getSimpleName() + " is missing");
        }
        try {
            return STRICT.readValue(json, type);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new QualityRefusal(400, code, type.getSimpleName() + " is not valid JSON for its schema: "
                    + e.getOriginalMessage().lines().findFirst().orElse("parse error"));
        }
    }
}
