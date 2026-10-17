package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.policy.QualityPipelines;
import dev.pointsman.gateway.quality.policy.QualityPolicyDocument;

import java.util.ArrayList;
import java.util.List;

/**
 * Fixture binding: what {@code QualityPolicyService} does at promotion for the PIPELINE and BASELINE halves of a
 * qualified entry (review 07 R4, review 10 C1) - every entry whose pipeline_digest is unset gets its profile's served
 * pipeline (no cascade), and its baseline_digest the baseline row's digest in {@code reg}. A fixture that wants a
 * legacy, unbound entry simply does not call this.
 */
public final class QualityTestPolicies {

    private QualityTestPolicies() {
    }

    public static QualityPolicyDocument bind(QualityPolicyDocument doc, dev.pointsman.gateway.registry.RegistrySnapshot reg) {
        QualityPipelines pipelines = QualityPipelines.none();
        List<QualityPolicyDocument.Profile> out = new ArrayList<>();
        for (QualityPolicyDocument.Profile p : doc.profiles()) {
            String pipeline = pipelines.of(p);
            List<QualityPolicyDocument.Qualified> qs = new ArrayList<>();
            for (QualityPolicyDocument.Qualified q : p.qualified() == null ? List.<QualityPolicyDocument.Qualified>of() : p.qualified()) {
                qs.add(new QualityPolicyDocument.Qualified(q.model(), q.modelVersion(), q.epochId(), q.specSha256(),
                        q.registryDigest(), q.evidenceExpiresAt(), q.pipelineDigest() == null ? pipeline : q.pipelineDigest(),
                        q.baselineDigest() == null ? dev.pointsman.gateway.quality.policy.RegistryDigests.of(
                                reg == null ? null : reg.entry(p.baseline())) : q.baselineDigest()));
            }
            out.add(new QualityPolicyDocument.Profile(p.id(), p.group(), p.defaultForGroup(), p.rubric(), p.baseline(),
                    p.baselineFallbacks(), p.orgs(), p.hints(), p.pipeline(), p.exploration(), qs, p.selection(), p.feedbackFloor()));
        }
        return new QualityPolicyDocument(doc.schema(), doc.expiresAt(), out);
    }

    public static String canonical(QualityPolicyDocument doc, dev.pointsman.gateway.registry.RegistrySnapshot reg) {
        return QualityEpochService.canonical(bind(doc, reg));
    }

    /** A v2 spec for one profile: 300 frozen tasks, gpt-4o-mini against baseline gpt-4o, through {@code cascade}. */
    public static java.util.Map<String, Object> spec(String profileId, String cascade) {
        java.util.Map<String, Object> spec = new java.util.LinkedHashMap<>();
        spec.put("schema", dev.pointsman.gateway.quality.adjudication.EvaluationSpec.SCHEMA);
        spec.put("profile_id", profileId);
        spec.put("rubric", java.util.Map.of("id", "fields", "version", "1"));
        spec.put("baseline", java.util.Map.of("model", "gpt-4o", "model_version", "2024-08-06"));
        spec.put("candidates", List.of(java.util.Map.of("model", "gpt-4o-mini", "model_version", "2024-07-18")));
        spec.put("groups", List.of("all"));
        spec.put("q_min", 0.9);
        spec.put("delta", 0.05);
        spec.put("severe_max", 0.05);
        spec.put("confidence", 0.95);
        spec.put("method", "clopper-pearson-bonferroni-v1");
        spec.put("design", "independent");
        spec.put("evidence_ttl_days", 30);
        spec.put("scope", java.util.Map.of("orgs", List.of()));
        spec.put("pipeline", java.util.Map.of("task_source", "group_default", "task_types", List.of(), "baseline_fallbacks",
                List.of(), "cascade", cascade));
        spec.put("illustrative", false);
        List<java.util.Map<String, Object>> tasks = new ArrayList<>();
        for (int i = 0; i < 300; i++) tasks.add(java.util.Map.of("task_id", "t" + i, "group", "all"));
        spec.put("manifest", java.util.Map.of("tasks", tasks));
        return spec;
    }

    /** The complete batch for {@link #spec}: the candidate succeeds everywhere, the baseline fails the last 5. */
    public static java.util.Map<String, Object> qualifyingBatch() {
        List<java.util.Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            rows.add(java.util.Map.of("task_id", "t" + i, "group", "all", "model", "gpt-4o-mini", "model_version",
                    "2024-07-18", "outcome", "success", "severe", false));
            rows.add(java.util.Map.of("task_id", "t" + i, "group", "all", "model", "gpt-4o", "model_version",
                    "2024-08-06", "outcome", i < 295 ? "success" : "failure", "severe", false));
        }
        return java.util.Map.of("schema", "pointsman.quality-eval-batch/v2", "rows", rows);
    }

    /** One policy profile qualifying gpt-4o-mini (epoch {@code epochId}) against baseline gpt-4o for {@code group}. */
    public static java.util.Map<String, Object> profile(String id, String group, String epochId) {
        java.util.Map<String, Object> p = new java.util.LinkedHashMap<>();
        p.put("id", id);
        p.put("group", group);
        p.put("default_for_group", true);
        p.put("rubric", java.util.Map.of("id", "fields", "version", "1"));
        p.put("baseline", "gpt-4o");
        p.put("baseline_fallbacks", List.of());
        p.put("orgs", List.of());
        p.put("hints", java.util.Map.of("trust", "none", "task_types", List.of()));
        p.put("pipeline", java.util.Map.of("task_source", "group_default"));
        p.put("exploration", java.util.Map.of("epsilon", 0.0));
        p.put("qualified", List.of(java.util.Map.of("model", "gpt-4o-mini", "model_version", "2024-07-18", "epoch_id", epochId)));
        return p;
    }
}
