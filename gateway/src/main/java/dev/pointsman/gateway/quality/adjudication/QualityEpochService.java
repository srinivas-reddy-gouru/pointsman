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

    public QualityEpochService(QualityEpochRepository epochs, QualityProperties props, AdminAuditor auditor) {
        this.epochs = epochs;
        this.props = props;
        this.auditor = auditor;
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
