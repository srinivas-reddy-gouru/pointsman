package dev.pointsman.gateway.quality.policy;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.quality.EvidenceKeys;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.QualityRefusal;
import dev.pointsman.gateway.quality.adjudication.Adjudication;
import dev.pointsman.gateway.quality.adjudication.EvaluationPipeline;
import dev.pointsman.gateway.quality.adjudication.EvaluationSpec;
import dev.pointsman.gateway.quality.adjudication.QualityEpoch;
import dev.pointsman.gateway.quality.adjudication.QualityEpochRepository;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.strategy.RoutingStrategies;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Preview, promote and roll back the quality policy. Promotion is MANUAL in this release; nothing in the gateway
 * promotes on its own.
 *
 * <h2>The server binds the evidence, not the draft</h2>
 * A draft names, per qualified model, the epoch that qualified it. The server then checks that epoch -
 * adjudicated, not illustrative, not re-specified after an earlier look on the same corpus, same profile, same
 * rubric, same task pipeline, the candidate's verdict QUALIFIED, evidence not expired, scope compatible - and
 * WRITES the bindings itself: the registry digest of the model row as it is now, the spec hash, and the evidence
 * expiry. A draft that asserts a binding of its own is refused, so a policy cannot claim evidence it lacks.
 *
 * <h2>Versions</h2>
 * Every promotion is a new immutable version with an audit row; the previous ACTIVE version becomes SUPERSEDED.
 * The caller states the version it expects to replace (optimistic concurrency). A rollback re-validates the old
 * document as a draft: evidence that has expired since, or a registry row that has drifted, is refused (or, on
 * request, dropped) - rollback never revives expired evidence.
 */
public class QualityPolicyService {

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final Set<String> TASK_SOURCES = Set.of("group_default", "hint", "jev");
    private static final Duration MAX_POLICY_LIFETIME = Duration.ofDays(365);

    public record Preview(boolean valid, List<String> errors, List<String> warnings, QualityPolicyDocument bound,
                          Long activeVersion, Map<String, Object> diff) {
    }

    private final QualityPolicyVersionRepository versions;
    private final QualityEpochRepository epochs;
    private final QualityEpochService epochService;
    private final ModelRegistry registry;
    private final Supplier<RoutingProperties> routing;
    private final QualityPolicySnapshot snapshot;
    private final AdminAuditor auditor;
    private final TransactionTemplate tx;
    private final QualityProperties props;
    private volatile Runnable controlChanged = () -> { };
    private final Supplier<Instant> clock;

    public QualityPolicyService(QualityPolicyVersionRepository versions, QualityEpochRepository epochs,
                                QualityEpochService epochService, ModelRegistry registry,
                                Supplier<RoutingProperties> routing, QualityPolicySnapshot snapshot,
                                AdminAuditor auditor, TransactionTemplate tx, QualityProperties props,
                                Supplier<Instant> clock) {
        this.versions = versions;
        this.epochs = epochs;
        this.epochService = epochService;
        this.registry = registry;
        this.routing = routing;
        this.snapshot = snapshot;
        this.auditor = auditor;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    /** Wired to {@code ControlPlaneChange.changed()} so a promotion reaches every instance. */
    public void setControlChanged(Runnable controlChanged) {
        this.controlChanged = controlChanged == null ? () -> { } : controlChanged;
    }

    /** How a profile's served pipeline is computed (the cascade groups come from configuration). */
    private volatile QualityPipelines pipelines = QualityPipelines.none();

    public void setPipelines(QualityPipelines pipelines) {
        this.pipelines = pipelines;
    }

    /** Fixture seam: the cascade verifier of each group ("none" where the cascade is off for it). */
    public void setCascadeVerifier(java.util.function.Function<String, String> cascadeVerifierOfGroup) {
        this.pipelines = new QualityPipelines(cascadeVerifierOfGroup);
    }

    public Preview preview(String draftJson) {
        if (draftJson == null || draftJson.length() > props.maxPolicyBytes()) {
            throw new QualityRefusal(413, "policy_too_large", "the draft is missing or exceeds max-policy-bytes");
        }
        QualityPolicyDocument draft = QualityEpochService.parse(draftJson, QualityPolicyDocument.class, "policy_malformed");
        return bind(draft, false, false);
    }

    public QualityPolicyVersion promote(String draftJson, Long expectedActiveVersion, String reason, String actor) {
        Preview p = preview(draftJson);
        if (!p.valid()) {
            throw new QualityRefusal(400, "policy_invalid", String.join("; ", p.errors()));
        }
        return write(p.bound(), expectedActiveVersion, reason, actor, null);
    }

    public QualityPolicyVersion rollback(long targetVersion, Long expectedActiveVersion, boolean dropExpired,
                                         String reason, String actor) {
        QualityPolicyVersion target = versions.findById(targetVersion)
                .orElseThrow(() -> new QualityRefusal(404, "version_not_found", "no policy version " + targetVersion));
        QualityPolicyDocument old = QualityEpochService.parse(target.getDocument(), QualityPolicyDocument.class,
                "policy_malformed");
        // The old document's own bindings are discarded and re-derived NOW: expiry and drift are judged today.
        Preview p = bind(stripBindings(old), true, dropExpired);
        if (!p.valid()) {
            throw new QualityRefusal(409, "rollback_refused", String.join("; ", p.errors()));
        }
        return write(p.bound(), expectedActiveVersion, reason, actor, targetVersion);
    }

    public List<QualityPolicyVersion> history(int limit) {
        return versions.findAllByOrderByVersionDesc(org.springframework.data.domain.PageRequest.of(0,
                Math.max(1, Math.min(limit, 200))));
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public org.springframework.data.domain.Page<QualityPolicyVersionRepository.Summary> historyPage(int page, int size, String search) {
        var request = dev.pointsman.gateway.api.admin.AdminPaging.browse(page, size, search,
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "version"));
        return versions.browse(search.strip().toLowerCase(java.util.Locale.ROOT), request);
    }

    public QualityPolicyVersion version(long version) {
        return versions.findById(version).orElseThrow(() -> new QualityRefusal(404, "version_not_found", "no such policy version"));
    }

    private QualityPolicyVersion write(QualityPolicyDocument bound, Long expected, String reason, String actor,
                                       Long rollbackOf) {
        if (reason == null || reason.isBlank() || reason.length() > 1000) {
            throw new QualityRefusal(400, "reason_required", "a reason (at most 1000 characters) is required");
        }
        String doc = QualityEpochService.canonical(bound);
        String sha = EvidenceKeys.sha256("quality-policy", doc);
        QualityPolicyVersion saved = tx.execute(status -> {
            var active = versions.findFirstByStatusOrderByVersionDesc(QualityPolicyVersion.Status.ACTIVE);
            Long activeVersion = active.map(QualityPolicyVersion::getVersion).orElse(null);
            if (!Objects.equals(activeVersion, expected)) {
                throw new QualityRefusal(409, "stale_expected_version", "the active version is " + activeVersion
                        + ", not " + expected + "; preview again against the current policy");
            }
            active.ifPresent(a -> {
                a.supersede();
                versions.saveAndFlush(a);
            });
            Long max = versions.maxVersion();
            QualityPolicyVersion row = versions.saveAndFlush(new QualityPolicyVersion(max == null ? 1 : max + 1, doc,
                    sha, bound.expiresAt(), actor, reason, rollbackOf));
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("version", row.getVersion());
            detail.put("previous", activeVersion);
            detail.put("document_sha256", sha);
            detail.put("reason", reason);
            if (rollbackOf != null) detail.put("rollback_of", rollbackOf);
            auditor.record(rollbackOf == null ? "quality.policy.promote" : "quality.policy.rollback",
                    "QUALITY_POLICY", row.getVersion(), detail);
            controlChanged.run();   // bumps control_version in THIS transaction; other instances reload on commit
            return row;
        });
        snapshot.install(saved);   // committed: this instance serves the new version without waiting for a poll
        return saved;
    }

    private Preview bind(QualityPolicyDocument draft, boolean rebinding, boolean dropInvalidEvidence) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Instant now = clock.get();
        if (draft == null || !QualityPolicyDocument.SCHEMA.equals(draft.schema())) {
            errors.add("schema must be " + QualityPolicyDocument.SCHEMA);
            return new Preview(false, errors, warnings, null, activeVersion(), Map.of());
        }
        if (draft.expiresAt() == null || !draft.expiresAt().isAfter(now)) {
            errors.add("expires_at must be in the future");
        } else if (draft.expiresAt().isAfter(now.plus(MAX_POLICY_LIFETIME))) {
            errors.add("expires_at may be at most 365 days ahead");
        }
        RoutingProperties rp = routing.get();
        RegistrySnapshot reg = registry.snapshot();
        List<QualityPolicyDocument.Profile> boundProfiles = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Map<String, Integer> defaults = new HashMap<>();
        Map<String, Set<String>> hintsByGroup = new HashMap<>();
        for (QualityPolicyDocument.Profile p : draft.profiles() == null ? List.<QualityPolicyDocument.Profile>of() : draft.profiles()) {
            String where = "profile " + (p == null ? "?" : p.id());
            if (p == null || !token(p.id()) || !ids.add(p.id())) {
                errors.add(where + ": id must be a unique token");
                continue;
            }
            RoutingProperties.ModelGroup group = p.group() == null || rp == null || rp.groups() == null ? null
                    : rp.groups().get(p.group());
            if (group == null) {
                errors.add(where + ": group '" + p.group() + "' is not a configured routing group");
                continue;
            }
            if (!RoutingStrategies.QUALITY_GUARDED.equals(RoutingStrategies.canonical(group.strategy()))) {
                warnings.add(where + ": group '" + p.group() + "' does not use strategy quality-guarded; the "
                        + "profile has no effect until it does");
            }
            Set<String> groupModels = new HashSet<>();
            if (group.candidates() != null) group.candidates().forEach(c -> groupModels.add(c.model()));
            if (Boolean.TRUE.equals(p.defaultForGroup())) defaults.merge(p.group(), 1, Integer::sum);
            if (p.rubric() == null || !token(p.rubric().id()) || !token(p.rubric().version())) {
                errors.add(where + ": rubric id and version are required tokens");
                continue;
            }
            if (p.baseline() == null || reg.entry(p.baseline()) == null) {
                errors.add(where + ": baseline '" + p.baseline() + "' is not a registry model");
            } else if (!groupModels.contains(p.baseline())) {
                errors.add(where + ": baseline '" + p.baseline() + "' is not a candidate of group " + p.group());
            }
            for (String f : p.baselineFallbacks() == null ? List.<String>of() : p.baselineFallbacks()) {
                if (reg.entry(f) == null || !groupModels.contains(f)) {
                    errors.add(where + ": baseline fallback '" + f + "' is not a registry model in group " + p.group());
                }
            }
            List<String> orgs = p.orgs() == null ? List.of() : p.orgs();
            for (String o : orgs) {
                try {
                    UUID.fromString(o);
                } catch (IllegalArgumentException e) {
                    errors.add(where + ": org '" + o + "' is not a UUID");
                }
            }
            String trust = p.hints() == null || p.hints().trust() == null ? "none" : p.hints().trust();
            if (!Set.of("none", "caller").contains(trust)) {
                errors.add(where + ": hints.trust must be none or caller");
            }
            if ("caller".equals(trust)) {
                for (String t : p.hints().taskTypes() == null ? List.<String>of() : p.hints().taskTypes()) {
                    try {
                        dev.pointsman.gateway.routing.bandit.TaskTypeClassifier.parseHint(t);
                    } catch (RuntimeException e) {
                        errors.add(where + ": hint task type '" + t + "' is not in the task-type vocabulary");
                    }
                    if (!hintsByGroup.computeIfAbsent(p.group(), g -> new HashSet<>()).add(t)) {
                        errors.add(where + ": hint '" + t + "' selects more than one profile of group " + p.group());
                    }
                }
            }
            String taskSource = p.pipeline() == null || p.pipeline().taskSource() == null ? "group_default"
                    : p.pipeline().taskSource();
            String classifier = p.pipeline() == null ? null : p.pipeline().classifier();
            if (!TASK_SOURCES.contains(taskSource)) {
                errors.add(where + ": pipeline.task_source must be group_default, hint or jev");
            } else if ("jev".equals(taskSource) && !token(classifier)) {
                errors.add(where + ": a jev task source must name its classifier version");
            }
            double eps = p.exploration() == null || p.exploration().epsilon() == null ? 0.0 : p.exploration().epsilon();
            if (!Double.isFinite(eps) || eps < 0.0 || eps > QualityPolicyDocument.MAX_EPSILON) {
                errors.add(where + ": exploration.epsilon must be in [0, " + QualityPolicyDocument.MAX_EPSILON + "]");
            }
            if (p.selection() != null && !QualityPolicyDocument.Profile.SELECTION_CHEAPEST.equals(p.selection())
                    && !QualityPolicyDocument.Profile.SELECTION_BANDIT.equals(p.selection())
                    && !QualityPolicyDocument.Profile.SELECTION_COST.equals(p.selection())) {
                errors.add(where + ": selection must be cheapest, bandit or cost");
            }
            if (p.feedbackFloor() != null) {
                if (!QualityPolicyDocument.Profile.SELECTION_COST.equals(p.selection())) {
                    errors.add(where + ": feedback_floor applies only to selection cost");
                } else if (!Double.isFinite(p.feedbackFloor()) || p.feedbackFloor() <= 0.0 || p.feedbackFloor() > 1.0) {
                    errors.add(where + ": feedback_floor must be in (0, 1]");
                }
            }
            List<QualityPolicyDocument.Qualified> boundQualified = new ArrayList<>();
            for (QualityPolicyDocument.Qualified q : p.qualified() == null ? List.<QualityPolicyDocument.Qualified>of() : p.qualified()) {
                List<String> qErrors = new ArrayList<>();
                QualityPolicyDocument.Qualified b = bindQualified(p, q, taskSource, classifier, orgs, groupModels,
                        reg, draft.expiresAt(), now, rebinding, qErrors);
                if (qErrors.isEmpty()) {
                    boundQualified.add(b);
                } else if (dropInvalidEvidence) {
                    warnings.add(where + ": dropped " + q.model() + " - " + String.join("; ", qErrors));
                } else {
                    errors.addAll(qErrors.stream().map(e -> where + ": " + e).toList());
                }
            }
            if (boundQualified.isEmpty()) {
                warnings.add(where + ": no qualified model - every request uses the declared baseline ("
                        + p.baseline() + "), whose quality evidence is not established (baseline_unqualified)");
            }
            boundProfiles.add(new QualityPolicyDocument.Profile(p.id(), p.group(), p.defaultForGroup(), p.rubric(),
                    p.baseline(), p.baselineFallbacks() == null ? List.of() : List.copyOf(p.baselineFallbacks()),
                    List.copyOf(orgs), new QualityPolicyDocument.Hints(trust,
                    p.hints() == null || p.hints().taskTypes() == null ? List.of() : List.copyOf(p.hints().taskTypes())),
                    new QualityPolicyDocument.Pipeline(taskSource, classifier),
                    new QualityPolicyDocument.Exploration(eps), List.copyOf(boundQualified), p.selection(),
                    p.feedbackFloor()));
        }
        Set<String> profiledGroups = new HashSet<>();
        boundProfiles.forEach(p -> profiledGroups.add(p.group()));
        for (String g : profiledGroups) {
            if (defaults.getOrDefault(g, 0) != 1) {
                errors.add("group " + g + " needs exactly one profile with default_for_group true");
            }
        }
        QualityPolicyDocument bound = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, draft.expiresAt(),
                List.copyOf(boundProfiles));
        return new Preview(errors.isEmpty(), List.copyOf(errors), List.copyOf(warnings), bound, activeVersion(),
                diff(bound));
    }

    private QualityPolicyDocument.Qualified bindQualified(QualityPolicyDocument.Profile p, QualityPolicyDocument.Qualified q,
                                                          String taskSource, String classifier, List<String> orgs,
                                                          Set<String> groupModels, RegistrySnapshot reg,
                                                          Instant policyExpiry, Instant now, boolean rebinding,
                                                          List<String> errors) {
        String m = q == null ? null : q.model();
        if (q == null || !token(q.model()) || !token(q.modelVersion())) {
            errors.add("qualified entries need model and model_version");
            return null;
        }
        if (!rebinding && (q.registryDigest() != null || q.specSha256() != null || q.evidenceExpiresAt() != null
                || q.pipelineDigest() != null || q.baselineDigest() != null)) {
            errors.add(m + ": registry_digest, spec_sha256, evidence_expires_at, pipeline_digest and baseline_digest are "
                    + "bound by the server, not the draft");
            return null;
        }
        if (!groupModels.contains(q.model())) {
            errors.add(m + " is not a candidate of group " + p.group());
            return null;
        }
        RegistrySnapshot.ModelEntry entry = reg.entry(q.model());
        if (entry == null) {
            errors.add(m + " is not in the registry");
            return null;
        }
        UUID epochId;
        try {
            epochId = UUID.fromString(String.valueOf(q.epochId()));
        } catch (IllegalArgumentException e) {
            errors.add(m + ": epoch_id must name an adjudicated epoch");
            return null;
        }
        QualityEpoch epoch = epochs.findById(epochId).orElse(null);
        if (epoch == null || epoch.getStatus() != QualityEpoch.Status.ADJUDICATED) {
            errors.add(m + ": epoch " + epochId + " is not adjudicated");
            return null;
        }
        if (epoch.isIllustrative()) {
            errors.add(m + ": epoch " + epochId + " is illustrative (synthetic thresholds) and can never promote");
            return null;
        }
        if (epoch.isRespecifiedAfterLook()) {
            errors.add(m + ": epoch " + epochId + " re-specified a corpus that had already been adjudicated "
                    + "(repeated looks); its verdict is recorded but cannot promote");
            return null;
        }
        java.util.Optional<UUID> earlier = epochService.earlierLook(epoch);
        if (earlier.isPresent()) {
            errors.add(m + ": epoch " + epochId + " was adjudicated after epoch " + earlier.get() + " on the same corpus "
                    + "(repeated looks, counted at promotion); its verdict is recorded but cannot promote");
            return null;
        }
        EvaluationSpec spec = epochService.spec(epoch);
        if (!spec.isV2() || epoch.getEvaluatedIdentity() == null) {
            errors.add(m + ": epoch " + epochId + " is a legacy (v1) epoch: its membership and evaluated identity were "
                    + "never verified (legacy_v1_unverified_membership); its verdict stays readable but cannot promote");
            return null;
        }
        if (spec.auditWindow() != null) {
            errors.add(m + ": epoch " + epochId + " is an observational audit window; it can reject or monitor but "
                    + "never qualify (route-selected populations are not comparable)");
            return null;
        }
        java.util.List<String> unpaired = dev.pointsman.gateway.quality.adjudication.Adjudicator.unpairedTasks(spec);
        if (!unpaired.isEmpty()) {
            // A1, the safe compatibility rule: a cohort registered before the pairing rule may have compared different
            // task populations; its verdict stays readable, and it never promotes as though it had been verified
            errors.add(m + ": epoch " + epochId + " compared unpaired cohorts (" + unpaired.size() + " task(s) not "
                    + "answered by every compared model; legacy_unpaired_cohort): its verdict stays readable but cannot "
                    + "promote");
            return null;
        }
        Adjudication result = epochService.result(epoch);
        if (result == null || result.status() != Adjudication.Status.ADJUDICATED) {
            errors.add(m + ": epoch " + epochId + " produced no verdicts (" + (result == null ? "no result" : result.status()) + ")");
            return null;
        }
        if (!p.id().equals(spec.profileId())) {
            errors.add(m + ": epoch " + epochId + " evaluated profile " + spec.profileId() + ", not " + p.id());
        }
        if (!spec.rubric().id().equals(p.rubric().id()) || !spec.rubric().version().equals(p.rubric().version())) {
            errors.add(m + ": epoch " + epochId + " used rubric " + spec.rubric().id() + "@" + spec.rubric().version()
                    + "; the profile's rubric differs, so the evidence does not apply");
        }
        if (!taskSource.equals(spec.pipeline().taskSource()) || !Objects.equals(classifier, spec.pipeline().classifier())) {
            errors.add(m + ": epoch " + epochId + " evaluated task source " + spec.pipeline().taskSource()
                    + (spec.pipeline().classifier() == null ? "" : " (" + spec.pipeline().classifier() + ")")
                    + "; the profile's pipeline differs, so model-only evidence cannot certify it");
        }
        if (!spec.scope().orgs().isEmpty() && (orgs.isEmpty() || !spec.scope().orgs().containsAll(orgs))) {
            errors.add(m + ": epoch " + epochId + " evidence came from organizations " + spec.scope().orgs()
                    + "; the profile must be restricted to a subset of them (no implicit pooling)");
        }
        String key = q.model() + "@" + q.modelVersion();
        Adjudication.CandidateResult verdict = result.candidates().get(key);
        if (verdict == null) {
            errors.add(m + ": " + key + " was not a candidate of epoch " + epochId);
        } else if (verdict.verdict() != Adjudication.Verdict.QUALIFIED) {
            errors.add(m + ": " + key + " was " + verdict.verdict() + " in epoch " + epochId);
        }
        Instant evidenceExpiry = epoch.getAdjudicatedAt().plus(Duration.ofDays(spec.evidenceTtlDays()));
        if (!evidenceExpiry.isAfter(now)) {
            errors.add(m + ": the evidence of epoch " + epochId + " expired at " + evidenceExpiry);
        }
        // R4: bind the EVALUATED identity, never "whatever the row says now". The server captured each evaluated
        // model's registry digest at registration, before any batch existed; a row repointed since then (an alias
        // moved to another upstream model) breaks the evidence on the FIRST promotion as well as on every later one.
        Map<String, String> evaluated = epochService.evaluatedIdentity(epoch);
        String digest = evaluated.get(key);
        String current = RegistryDigests.of(entry);
        if (digest == null) {
            errors.add(m + ": epoch " + epochId + " recorded no evaluated identity for " + key);
        } else if (!digest.equals(current)) {
            errors.add(m + ": the registry row for " + q.model() + " changed since it was evaluated in epoch " + epochId
                    + " (model drift); re-evaluate");
        }
        String baselineEvaluated = null;
        if (!p.baseline().equals(spec.baseline().model())) {
            errors.add(m + ": epoch " + epochId + " was evaluated against baseline " + spec.baseline().model()
                    + "; the profile's baseline is " + p.baseline() + ", so the relative evidence does not apply");
        } else {
            baselineEvaluated = evaluated.get(spec.baseline().key());
            if (baselineEvaluated == null || !baselineEvaluated.equals(RegistryDigests.of(reg.entry(p.baseline())))) {
                errors.add(m + ": the evaluated baseline " + spec.baseline().key() + " changed in the registry since epoch "
                        + epochId + "; the relative evidence no longer describes the served baseline");
            }
        }
        String pipeline = EvaluationPipeline.of(spec);
        if (!pipeline.equals(pipelines.of(p))) {
            errors.add(m + ": epoch " + epochId + " evaluated a different pipeline (task source, classifier, task-type "
                    + "mapping, baseline chain or cascade verifier) than this profile serves; re-evaluate through it");
        }
        if (!errors.isEmpty()) {
            return null;
        }
        Instant bounded = policyExpiry != null && policyExpiry.isBefore(evidenceExpiry) ? policyExpiry : evidenceExpiry;
        return new QualityPolicyDocument.Qualified(q.model(), q.modelVersion(), epochId.toString(), epoch.getSpecSha256(),
                digest, bounded, pipeline, baselineEvaluated);
    }

    private static QualityPolicyDocument stripBindings(QualityPolicyDocument doc) {
        // Keep the digest for the drift comparison; expiry and spec hash are re-derived.
        List<QualityPolicyDocument.Profile> ps = new ArrayList<>();
        for (QualityPolicyDocument.Profile p : doc.profiles()) {
            List<QualityPolicyDocument.Qualified> qs = new ArrayList<>();
            for (QualityPolicyDocument.Qualified q : p.qualified()) {
                qs.add(new QualityPolicyDocument.Qualified(q.model(), q.modelVersion(), q.epochId(), null,
                        q.registryDigest(), null));
            }
            ps.add(new QualityPolicyDocument.Profile(p.id(), p.group(), p.defaultForGroup(), p.rubric(), p.baseline(),
                    p.baselineFallbacks(), p.orgs(), p.hints(), p.pipeline(), p.exploration(), qs, p.selection(),
                    p.feedbackFloor()));
        }
        return new QualityPolicyDocument(doc.schema(), doc.expiresAt(), ps);
    }

    private Map<String, Object> diff(QualityPolicyDocument bound) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Set<String>> before = new HashMap<>();
        Map<String, String> baselineBefore = new HashMap<>();
        snapshot.current().ifPresent(l -> l.byGroup().values().forEach(ps -> ps.forEach(p -> {
            before.put(p.id(), p.qualified().keySet());
            baselineBefore.put(p.id(), p.baselineChain().get(0));
        })));
        for (QualityPolicyDocument.Profile p : bound.profiles()) {
            Set<String> now = new HashSet<>();
            p.qualified().forEach(q -> now.add(q.model()));
            Set<String> was = before.getOrDefault(p.id(), Set.of());
            Set<String> added = new HashSet<>(now);
            added.removeAll(was);
            Set<String> removed = new HashSet<>(was);
            removed.removeAll(now);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("added_qualified", added.stream().sorted().toList());
            d.put("removed_qualified", removed.stream().sorted().toList());
            d.put("baseline", p.baseline());
            d.put("baseline_changed", baselineBefore.containsKey(p.id()) && !baselineBefore.get(p.id()).equals(p.baseline()));
            d.put("new_profile", !before.containsKey(p.id()));
            out.put(p.id(), d);
        }
        return out;
    }

    private Long activeVersion() {
        return snapshot.current().map(QualityPolicySnapshot.Loaded::version).orElse(null);
    }

    private static boolean token(String s) {
        return s != null && TOKEN.matcher(s).matches();
    }
}
