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
     * The corpus identity of an AUDIT WINDOW, pinned in the spec BEFORE the window is sealed: the profile and the
     * half-open interval [from, to). An operator computes it when registering the spec; nothing about the window's
     * outcomes can influence it.
     */
    public static String auditWindowCorpus(String profileId, java.time.Instant from, java.time.Instant to) {
        return EvidenceKeys.sha256("audit-window/v1", profileId, from.toString(), to.toString());
    }

    /**
     * Seal the audit-lane selections of [from, to) as this epoch's ONE batch and adjudicate it. Every selected job is a
     * row; its outcome is the decision's derived TRUSTED label for the spec's rubric, or {@code missing} (no label, a
     * conflict, a judge-only label, an expired job) - so an unlabelled selection makes the cohort INCOMPLETE instead of
     * vanishing. A window with any DROPPED selection is refused: the pre-specified sample is not what was recorded.
     */
    @Transactional
    public QualityEpoch sealAuditWindow(UUID epochId, java.time.Instant from, java.time.Instant to, String actor) {
        QualityEpoch epoch = epochs.findById(epochId)
                .orElseThrow(() -> new QualityRefusal(404, "epoch_not_found", "no such epoch"));
        if (epoch.getStatus() != QualityEpoch.Status.REGISTERED) {
            throw new QualityRefusal(409, "epoch_already_adjudicated", "this epoch already has its one adjudication");
        }
        if (from == null || to == null || !from.isBefore(to)) {
            throw new QualityRefusal(400, "window_invalid", "from must be before to");
        }
        if (!to.isBefore(java.time.Instant.now())) {
            throw new QualityRefusal(409, "window_open", "the window has not closed yet; labels may still arrive");
        }
        EvaluationSpec spec = parse(epoch.getSpec(), EvaluationSpec.class, "spec_malformed");
        if (!List.of("all").equals(spec.groups())) {
            throw new QualityRefusal(422, "spec_unsupported", "an audit window carries no subgroup labels; its spec "
                    + "must declare groups [\"all\"]");
        }
        if (!auditWindowCorpus(spec.profileId(), from, to).equals(spec.corpusSha256())) {
            throw new QualityRefusal(409, "window_not_preregistered", "the spec's corpus_sha256 is not this window's "
                    + "identity (profile, from, to); register the window before sealing it");
        }
        Long drops = jdbc.queryForObject("SELECT COALESCE(SUM(dropped), 0) FROM quality_audit_drops WHERE profile_id = ? "
                        + "AND hour_start >= ? AND hour_start < ?", Long.class, spec.profileId(),
                java.sql.Timestamp.from(from.truncatedTo(java.time.temporal.ChronoUnit.HOURS)), java.sql.Timestamp.from(to));
        if (drops != null && drops > 0) {
            throw new QualityRefusal(409, "audit_window_incomplete", drops + " audit selection(s) in this window were "
                    + "dropped under load; the recorded sample is not the pre-specified one");
        }
        Map<String, String> versionOf = new LinkedHashMap<>();
        versionOf.put(spec.baseline().model(), spec.baseline().modelVersion());
        for (EvaluationSpec.ModelRef c : spec.candidates()) {
            if (versionOf.putIfAbsent(c.model(), c.modelVersion()) != null) {
                throw new QualityRefusal(422, "spec_unsupported", "an audit window cannot tell two versions of "
                        + c.model() + " apart");
            }
        }
        var page = org.springframework.data.domain.PageRequest.of(0, props.maxBatchRows() + 1);
        var selected = auditJobs.findByProfileIdAndSelectedAtGreaterThanEqualAndSelectedAtLessThanOrderBySelectedAtAsc(
                spec.profileId(), from, to, page);
        if (selected.size() > props.maxBatchRows()) {
            throw new QualityRefusal(413, "batch_too_large", "the window holds more selections than max-batch-rows");
        }
        List<EvaluationBatch.Row> rows = new ArrayList<>();
        for (var job : selected) {
            String version = versionOf.get(job.getServedModel());
            if (version == null) {
                continue;   // served by a model outside the spec (reported by count below)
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
            rows.add(new EvaluationBatch.Row(job.getId().toString(), "all", job.getServedModel(), version, outcome,
                    label.map(l -> l.severe() && "failure".equals(outcome)).orElse(false), null));
        }
        EvaluationBatch batch = new EvaluationBatch(EvaluationBatch.SCHEMA, spec.corpusSha256(), rows.size(), rows);
        QualityEpoch done = adjudicateBatch(epoch, spec, batch, actor);
        auditor.record("quality.epoch.seal_audit_window", "QUALITY_EPOCH", epoch.getId(), Map.of(
                "from", from.toString(), "to", to.toString(), "selected", selected.size(), "rows", rows.size(),
                "excluded_other_models", selected.size() - rows.size()));
        return done;
    }

    public record Registered(QualityEpoch epoch, boolean created) {
    }

    @Transactional
    public Registered register(String specJson, String actor) {
        if (specJson == null || specJson.length() > 262_144) {
            throw new QualityRefusal(400, "spec_too_large", "the spec is missing or larger than 256 KiB");
        }
        EvaluationSpec spec = parse(specJson, EvaluationSpec.class, "spec_malformed");
        List<String> errors = Adjudicator.validateSpec(spec);
        if (!errors.isEmpty()) {
            throw new QualityRefusal(errors.stream().anyMatch(e -> e.startsWith("UNSUPPORTED")) ? 422 : 400,
                    errors.stream().anyMatch(e -> e.startsWith("UNSUPPORTED")) ? "spec_unsupported" : "spec_invalid",
                    String.join("; ", errors));
        }
        String canonical = canonical(spec);
        String sha = EvidenceKeys.sha256("quality-eval-spec", canonical);
        var existing = epochs.findBySpecSha256(sha);
        if (existing.isPresent()) {
            return new Registered(existing.get(), false);
        }
        long looks = epochs.countByProfileIdAndCorpusSha256AndStatus(spec.profileId(), spec.corpusSha256(),
                QualityEpoch.Status.ADJUDICATED);
        QualityEpoch epoch = epochs.save(new QualityEpoch(spec.profileId(), canonical, sha, spec.corpusSha256(),
                Boolean.TRUE.equals(spec.illustrative()), looks > 0, (int) Math.min(Integer.MAX_VALUE, looks), actor));
        auditor.record("quality.epoch.register", "QUALITY_EPOCH", epoch.getId(), Map.of(
                "profile_id", spec.profileId(), "spec_sha256", sha, "respecified_after_look", looks > 0));
        return new Registered(epoch, true);
    }

    @Transactional
    public QualityEpoch adjudicate(UUID epochId, String batchJson, String actor) {
        QualityEpoch epoch = epochs.findById(epochId)
                .orElseThrow(() -> new QualityRefusal(404, "epoch_not_found", "no such epoch"));
        if (epoch.getStatus() != QualityEpoch.Status.REGISTERED) {
            throw new QualityRefusal(409, "epoch_already_adjudicated", "this epoch already has its one "
                    + "adjudication; register a new spec (a new epoch) to evaluate again - the earlier result stays");
        }
        EvaluationBatch batch = parse(batchJson, EvaluationBatch.class, "batch_malformed");
        if (batch.rows() != null && batch.rows().size() > props.maxBatchRows()) {
            throw new QualityRefusal(413, "batch_too_large", "the batch exceeds pointsman.quality.max-batch-rows ("
                    + props.maxBatchRows() + ")");
        }
        EvaluationSpec spec = parse(epoch.getSpec(), EvaluationSpec.class, "spec_malformed");
        return adjudicateBatch(epoch, spec, batch, actor);
    }

    private QualityEpoch adjudicateBatch(QualityEpoch epoch, EvaluationSpec spec, EvaluationBatch batch, String actor) {
        String batchSha = batchSha(batch);
        Adjudication result = Adjudicator.adjudicate(spec, epoch.getSpecSha256(), batch, batchSha);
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
