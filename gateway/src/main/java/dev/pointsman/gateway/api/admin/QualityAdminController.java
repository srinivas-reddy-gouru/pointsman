package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import dev.pointsman.gateway.api.ErrorEnvelope;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.quality.QualityEvidenceService;
import dev.pointsman.gateway.quality.QualityLabels;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.QualityRefusal;
import dev.pointsman.gateway.quality.QualitySource;
import dev.pointsman.gateway.quality.QualityValidator;
import dev.pointsman.gateway.quality.QualityValidatorRepository;
import dev.pointsman.gateway.quality.adjudication.QualityEpoch;
import dev.pointsman.gateway.quality.adjudication.QualityEpochRepository;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.policy.QualityPolicyService;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersion;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The quality-guarded routing control surface ({@code /admin/quality}). Authorization is decided IN EACH HANDLER
 * (the dashboard hides what a role cannot do, but a direct call is refused here regardless):
 * <ul>
 *   <li>policy, epochs, adjudication and the overall status: root ADMIN (gate {@code admin.quality});</li>
 *   <li>an organization's validators and evidence counts: that organization's ADMIN (legacy TENANT_ADMIN) or root
 *       ADMIN (gate {@code admin.org.quality}).</li>
 * </ul>
 * Every write is audited in its own transaction. Writes are refused with 503 while the feature is disabled.
 */
@RestController
@RequestMapping("/admin/quality")
public class QualityAdminController {

    private final ControlPlaneAuthz authz;
    private final QualityProperties props;
    private final QualityValidatorRepository validators;
    private final QualityEpochService epochs;
    private final QualityEpochRepository epochRows;
    private final QualityEvidenceService evidence;
    private final ObjectProvider<QualityPolicyService> policy;
    private final ObjectProvider<QualityPolicySnapshot> snapshot;
    private final AdminAuditor auditor;
    private final dev.pointsman.gateway.identity.ApiKeyRepository keys;
    private final ObjectProvider<dev.pointsman.gateway.quality.audit.QualityAuditService> audit;
    private final ObjectProvider<dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger> auxLedger;
    private final dev.pointsman.gateway.quality.audit.QualityAuditJobRepository auditJobs;
    private ObjectProvider<dev.pointsman.gateway.quality.observation.QualityDecisionObserver> observerProvider;
    private ObjectProvider<dev.pointsman.gateway.quality.observation.AlternativeAnswerCollector> alternativesProvider;

    @org.springframework.beans.factory.annotation.Autowired
    void setObservation(ObjectProvider<dev.pointsman.gateway.quality.observation.QualityDecisionObserver> observer,
                        ObjectProvider<dev.pointsman.gateway.quality.observation.AlternativeAnswerCollector> alternatives) {
        this.observerProvider = observer;
        this.alternativesProvider = alternatives;
    }

    public QualityAdminController(ControlPlaneAuthz authz, QualityProperties props, QualityValidatorRepository validators,
                                  QualityEpochService epochs, QualityEpochRepository epochRows,
                                  QualityEvidenceService evidence, ObjectProvider<QualityPolicyService> policy,
                                  ObjectProvider<QualityPolicySnapshot> snapshot, AdminAuditor auditor,
                                  dev.pointsman.gateway.identity.ApiKeyRepository keys,
                                  ObjectProvider<dev.pointsman.gateway.quality.audit.QualityAuditService> audit,
                                  ObjectProvider<dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger> auxLedger,
                                  dev.pointsman.gateway.quality.audit.QualityAuditJobRepository auditJobs) {
        this.authz = authz;
        this.props = props;
        this.validators = validators;
        this.epochs = epochs;
        this.epochRows = epochRows;
        this.evidence = evidence;
        this.policy = policy;
        this.snapshot = snapshot;
        this.auditor = auditor;
        this.keys = keys;
        this.audit = audit;
        this.auxLedger = auxLedger;
        this.auditJobs = auditJobs;
    }

    // ── status ──────────────────────────────────────────────────────────────────

    /** What the gateway is ACTUALLY doing: enabled or not, the policy version held, its expiry, every profile's
     *  qualified models with evidence expiry, and the last refresh problem. Absent data is said, never zeroed. */
    @GetMapping("/status")
    public Map<String, Object> status() { return status(true); }
    @GetMapping("/status/summary")
    public Map<String,Object> summary() { return status(false); }
    private Map<String,Object> status(boolean includeProfiles) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", props.enabled());
        QualityPolicySnapshot snap = snapshot.getIfAvailable();
        var loaded = snap == null ? null : snap.current().orElse(null);
        out.put("policy_loaded", loaded != null);
        out.put("last_problem", snap == null ? "feature_disabled" : snap.lastProblem());
        // R7: what a cascade acceptance means, stated where operators look - a FORMAT check, never correctness.
        Map<String, Object> cascade = new LinkedHashMap<>();
        cascade.put("enabled", props.enabled() && props.cascade().enabled());
        cascade.put("groups", props.cascade().groups());
        cascade.put("verifier", props.cascade().enabled() ? props.cascade().verifier() : null);
        cascade.put("check", "format");
        cascade.put("semantic_verification", "not_implemented");
        cascade.put("evidence", "a format acceptance is never quality evidence and moves no success count");
        out.put("cascade", cascade);
        if (loaded != null) {
            Instant now = Instant.now();
            out.put("policy_version", loaded.version());
            out.put("policy_expires_at", loaded.expiresAt());
            out.put("policy_expired", loaded.expired(now));
            out.put("profile_total",loaded.byGroup().values().stream().mapToLong(List::size).sum());
            if(includeProfiles) out.put("profiles",loaded.byGroup().values().stream().flatMap(List::stream).map(p->profileView(p,true,loaded.version())).toList());
        }
        return out;
    }

    private Map<String,Object> profileView(QualityPolicySnapshot.RuntimeProfile p,boolean includeQualified,long version) {
        Instant now=Instant.now();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", p.id());
                m.put("group", p.group());
                m.put("default_for_group", p.defaultForGroup());
                m.put("rubric", p.rubricId() + "@" + p.rubricVersion());
                m.put("baseline_chain", p.baselineChain());
                m.put("baseline_evidence", p.qualified().containsKey(p.baselineChain().get(0))
                        ? "qualified" : "baseline_unqualified");
                m.put("orgs", p.orgs().isEmpty() ? "all" : p.orgs());
                m.put("task_source", p.taskSource());
                m.put("exploration_epsilon", p.epsilon());
                m.put("selection", p.selection());
                m.put("feedback_floor", p.feedbackFloor());
                List<Map<String, Object>> q = new ArrayList<>();
                if (includeQualified) p.qualified().values().forEach(x -> {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("model", x.model());
                    e.put("model_version", x.modelVersion());
                    e.put("epoch_id", x.epochId());
                    e.put("evidence_expires_at", x.evidenceExpiresAt());
                    e.put("state", x.evidenceExpiresAt().isAfter(now) ? "qualified" : "stale");
                    q.add(e);
                });
                m.put("qualified", q);
                if (!includeQualified) { m.put("qualified_total", p.qualified().size()); m.put("policy_version", version); }
        return m;
    }
    public record ProfilePage(List<Map<String,Object>> items,long total,int page,int size) { }
    private QualityPolicySnapshot.Loaded heldPolicy() {
        authz.requireAtLeast("admin.quality",TargetKind.ROOT,null,Role.ADMIN,authz.oldOperatorRule());
        var snap=snapshot.getIfAvailable();
        return snap==null?null:snap.current().orElse(null);
    }
    @GetMapping("/profiles/page")
    public ProfilePage profiles(@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="10") int size,@RequestParam(defaultValue="") String search) {
        var loaded=heldPolicy();AdminPaging.browse(page,size,search,org.springframework.data.domain.Sort.unsorted());
        if(loaded==null)return new ProfilePage(List.of(),0,page,size);
        String needle=search.strip().toLowerCase(java.util.Locale.ROOT);
        var matches=loaded.byGroup().values().stream().flatMap(List::stream).filter(p->
                (p.id()+" "+p.group()+" "+p.rubricId()).toLowerCase(java.util.Locale.ROOT).contains(needle)
                ||p.qualified().keySet().stream().anyMatch(id->id.toLowerCase(java.util.Locale.ROOT).contains(needle)))
                .sorted(java.util.Comparator.comparing(QualityPolicySnapshot.RuntimeProfile::id)).toList();
        return new ProfilePage(matches.stream().skip((long)page*size).limit(size).map(p->profileView(p,false,loaded.version())).toList(),matches.size(),page,size);
    }
    @GetMapping("/profiles/qualified/page")
    public ProfilePage qualified(@RequestParam String id,@RequestParam long version,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size,@RequestParam(defaultValue="") String search) {
        var loaded=heldPolicy();AdminPaging.browse(page,size,search,org.springframework.data.domain.Sort.unsorted());
        if(id.isBlank()||id.length()>255)throw new QualityRefusal(400,"profile_invalid","Invalid profile ID");
        if(loaded==null||loaded.version()!=version)throw new QualityRefusal(409,"quality_policy_changed","Refresh the profile list: the held quality policy changed");
        var profile=loaded.byGroup().values().stream().flatMap(List::stream).filter(p->p.id().equals(id)).findFirst()
                .orElseThrow(()->new QualityRefusal(404,"profile_not_found","unknown profile"));
        String needle=search.strip().toLowerCase(java.util.Locale.ROOT);Instant now=Instant.now();
        var matches=profile.qualified().values().stream().filter(q->(q.model()+" "+q.modelVersion()+" "+(q.evidenceExpiresAt().isAfter(now)?"qualified":"stale")).toLowerCase(java.util.Locale.ROOT).contains(needle))
                .sorted(java.util.Comparator.comparing(QualityPolicySnapshot.QualifiedModel::model)).toList();
        return new ProfilePage(matches.stream().skip((long)page*size).limit(size).map(q->Map.<String,Object>of("model",q.model(),"model_version",q.modelVersion(),"epoch_id",q.epochId(),"evidence_expires_at",q.evidenceExpiresAt(),"state",q.evidenceExpiresAt().isAfter(now)?"qualified":"stale")).toList(),matches.size(),page,size);
    }

    // ── validators (organization-scoped) ───────────────────────────────────────────

    public record ValidatorRequest(@JsonProperty("key_id") UUID keyId, @JsonProperty("name") String name,
                                   @JsonProperty("rubrics") List<String> rubrics,
                                   @JsonProperty("gold_allowed") Boolean goldAllowed) {
    }

    @PostMapping("/orgs/{orgId}/validators")
    @Transactional
    public ResponseEntity<Map<String, Object>> registerValidator(@PathVariable UUID orgId, @RequestBody ValidatorRequest req) {
        authz.requireAtLeast("admin.org.quality", TargetKind.ORG, orgId, Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        enabled();
        if (req == null || req.keyId() == null || req.name() == null || req.name().isBlank() || req.name().length() > 128
                || req.rubrics() == null || req.rubrics().isEmpty()
                || req.rubrics().stream().anyMatch(r -> r == null || !r.matches("[A-Za-z0-9._:-]{1,128}"))) {
            throw new QualityRefusal(400, "validator_invalid", "key_id, a name (<=128) and at least one rubric token are required");
        }
        if (keys.findById(req.keyId()).filter(k -> orgId.equals(k.getOrgId())).isEmpty()) {
            // Same answer for a missing key and another organization's key: existence must not leak across tenants.
            throw new QualityRefusal(404, "key_not_found", "no such key in this organization");
        }
        if (validators.findByOrgIdAndKeyId(orgId, req.keyId()).isPresent()) {
            throw new QualityRefusal(409, "validator_exists", "this key is already registered for the organization");
        }
        QualityValidator v = validators.save(new QualityValidator(orgId, req.keyId(), req.name(), req.rubrics(),
                Boolean.TRUE.equals(req.goldAllowed()), actor()));
        auditor.record("quality.validator.register", "QUALITY_VALIDATOR", v.getId(), Map.of(
                "org_id", orgId.toString(), "key_id", req.keyId().toString(), "rubrics", req.rubrics(),
                "gold_allowed", v.isGoldAllowed()));
        return ResponseEntity.status(201).body(validatorView(v));
    }

    @GetMapping("/orgs/{orgId}/validators")
    public List<Map<String, Object>> listValidators(@PathVariable UUID orgId) {
        authz.requireAtLeast("admin.org.quality", TargetKind.ORG, orgId, Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        return validators.findByOrgIdOrderByCreatedAtAsc(orgId).stream().map(QualityAdminController::validatorView).toList();
    }

    @PostMapping("/orgs/{orgId}/validators/{id}/deactivate")
    @Transactional
    public Map<String, Object> deactivateValidator(@PathVariable UUID orgId, @PathVariable UUID id) {
        authz.requireAtLeast("admin.org.quality", TargetKind.ORG, orgId, Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        QualityValidator v = validators.findById(id).filter(x -> x.getOrgId().equals(orgId))
                .orElseThrow(() -> new QualityRefusal(404, "validator_not_found", "no such validator in this organization"));
        v.deactivate();
        validators.save(v);
        auditor.record("quality.validator.deactivate", "QUALITY_VALIDATOR", id, Map.of("org_id", orgId.toString()));
        return validatorView(v);
    }

    /** Derived counts for one evidence key, by namespace. Independent counts only; voluntary and proxy separate. */
    @GetMapping("/orgs/{orgId}/evidence/{evidenceKey}")
    public Map<String, Object> evidenceCounts(@PathVariable UUID orgId, @PathVariable String evidenceKey) {
        authz.requireAtLeast("admin.org.quality", TargetKind.ORG, orgId, Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        if (!evidenceKey.matches("[0-9a-f]{64}")) {
            throw new QualityRefusal(400, "evidence_key_invalid", "evidence_key is a 64-hex digest");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rules", QualityLabels.RULES);
        evidence.counts(orgId, evidenceKey, 50_000).forEach((ns, c) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("independent", c.independent());
            m.put("successes", c.successes());
            m.put("failures", c.failures());
            m.put("severe", c.severe());
            m.put("conflicts", c.conflicts());
            m.put("overridden", c.overridden());
            m.put("qualification_use", ns == QualitySource.Namespace.TRUSTED
                    ? "only through a sealed evaluation batch" : "never");
            out.put(ns.name().toLowerCase(java.util.Locale.ROOT), m);
        });
        return out;
    }

    // ── epochs and adjudication (operator) ─────────────────────────────────────────

    @PostMapping("/epochs")
    public ResponseEntity<Map<String, Object>> registerEpoch(@RequestBody JsonNode spec) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        enabled();
        QualityEpochService.Registered r = epochs.register(spec == null ? null : spec.toString(), actor());
        return ResponseEntity.status(r.created() ? 201 : 200).body(epochView(r.epoch(), true));
    }

    @PostMapping("/epochs/{id}/adjudicate")
    public Map<String, Object> adjudicate(@PathVariable UUID id, @RequestBody JsonNode batch) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        enabled();
        return epochView(epochs.adjudicate(id, batch == null ? null : batch.toString(), actor()), true);
    }

    @GetMapping("/epochs")
    public List<Map<String, Object>> listEpochs(@RequestParam(name = "profile_id", required = false) String profileId,
                                                @RequestParam(name = "limit", defaultValue = "50") int limit) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var page = PageRequest.of(0, Math.max(1, Math.min(limit, 200)));
        List<QualityEpoch> rows = profileId == null ? epochRows.findAllByOrderByRegisteredAtDesc(page)
                : epochRows.findByProfileIdOrderByRegisteredAtDesc(profileId, page);
        return rows.stream().map(e -> epochView(e, false)).toList();
    }

    @GetMapping("/epochs/page")
    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public PageResponse<Map<String, Object>> epochPage(@RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size, @RequestParam(defaultValue = "") String search) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var request = AdminPaging.browse(page, size, search,
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "registeredAt", "id"));
        return PageResponse.of(epochRows.browse(search.strip().toLowerCase(java.util.Locale.ROOT), request), QualityAdminController::epochSummary);
    }

    @GetMapping("/epochs/{id}")
    public Map<String, Object> getEpoch(@PathVariable UUID id) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return epochView(epochRows.findById(id).orElseThrow(() -> new QualityRefusal(404, "epoch_not_found", "no such epoch")), true);
    }

    // ── policy (operator) ───────────────────────────────────────────────────────────

    @PostMapping("/policy/preview")
    public QualityPolicyService.Preview preview(@RequestBody JsonNode draft) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return policyService().preview(draft == null ? null : draft.toString());
    }

    public record PromoteRequest(@JsonProperty("document") JsonNode document,
                                 @JsonProperty("expected_version") Long expectedVersion,
                                 @JsonProperty("reason") String reason) {
    }

    @PostMapping("/policy/promote")
    public Map<String, Object> promote(@RequestBody PromoteRequest req) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        QualityPolicyVersion v = policyService().promote(req.document() == null ? null : req.document().toString(),
                req.expectedVersion(), req.reason(), actor());
        return versionView(v);
    }

    public record RollbackRequest(@JsonProperty("target_version") Long targetVersion,
                                  @JsonProperty("expected_version") Long expectedVersion,
                                  @JsonProperty("drop_expired") Boolean dropExpired,
                                  @JsonProperty("reason") String reason) {
    }

    @PostMapping("/policy/rollback")
    public Map<String, Object> rollback(@RequestBody RollbackRequest req) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        if (req == null || req.targetVersion() == null) {
            throw new QualityRefusal(400, "target_required", "target_version is required");
        }
        return versionView(policyService().rollback(req.targetVersion(), req.expectedVersion(),
                Boolean.TRUE.equals(req.dropExpired()), req.reason(), actor()));
    }

    @GetMapping("/policy/versions")
    public List<Map<String, Object>> versions(@RequestParam(name = "limit", defaultValue = "50") int limit) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return policyService().history(limit).stream().map(QualityAdminController::versionView).toList();
    }

    @GetMapping("/policy/versions/page")
    public PageResponse<Map<String, Object>> versionPage(@RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size, @RequestParam(defaultValue = "") String search) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return PageResponse.of(policyService().historyPage(page, size, search), QualityAdminController::versionSummary);
    }

    @GetMapping("/policy/versions/{version}")
    public Map<String, Object> version(@PathVariable long version) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        QualityPolicyVersion v = policyService().version(version);
        Map<String, Object> m = versionView(v);
        m.put("document", v.getDocument());
        return m;
    }

    // ── audit lane and auxiliary account (operator) ──────────────────────────────

    @GetMapping("/audit")
    public Map<String, Object> audit() {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", props.audit().enabled());
        out.put("sample_rate", props.audit().sampleRate());
        var lane = audit.getIfAvailable();
        out.put("queued", lane == null ? null : lane.queued());
        out.put("dropped_since_process_start", lane == null ? null : lane.droppedSinceStart());
        Map<String, Long> byStatus = new LinkedHashMap<>();
        auditJobs.countByStatus().forEach(r -> byStatus.put(String.valueOf(r[0]), ((Number) r[1]).longValue()));
        out.put("jobs_by_status", byStatus);
        out.put("note", "inclusion probability is the chance of SELECTION, not of a label being obtained");
        return out;
    }

    @GetMapping("/audit-window-corpus")
    public Map<String, Object> auditWindowCorpus(@RequestParam("profile_id") String profileId,
                                                 @RequestParam("from") String from, @RequestParam("to") String to) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        Instant f = instant(from);
        Instant t = instant(to);
        return Map.of("profile_id", profileId, "from", f.toString(), "to", t.toString(),
                "corpus_sha256", QualityEpochService.auditWindowCorpus(profileId, f, t),
                "use", "the identity a v2 spec with this audit_window derives; register the spec BEFORE the window opens");
    }

    public record WindowRequest(@JsonProperty("from") String from, @JsonProperty("to") String to) {
    }

    @PostMapping("/epochs/{id}/seal-audit-window")
    public Map<String, Object> sealAuditWindow(@PathVariable UUID id, @RequestBody WindowRequest req) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        if (!props.enabled()) {
            throw new QualityRefusal(503, "quality_disabled", "quality-guarded routing is disabled; nothing was written");
        }
        if (req == null) {
            throw new QualityRefusal(400, "window_invalid", "from and to are required");
        }
        return epochView(epochs.sealAuditWindow(id, instant(req.from()), instant(req.to()), actor()), true);
    }

    @GetMapping("/auxiliary")
    public Map<String, Object> auxiliary() {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var ledger = auxLedger.getIfAvailable();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", props.aux().enabled());
        if (ledger == null || !props.aux().enabled()) {
            out.put("state", "disabled: no auxiliary attempt is admitted and no tenant is ever charged for one");
            return out;
        }
        var snap = ledger.snapshot();
        out.put("account_id", snap.accountId());
        out.put("calls_used", snap.callsUsed());
        out.put("max_calls", props.aux().maxCalls());
        out.put("spent_micros", snap.spentMicros());
        out.put("reserved_micros", snap.reservedMicros());
        out.put("unknown_exposure_micros", snap.unknownMicros());
        out.put("max_spend_micros_including_reserved_and_unknown", props.aux().maxSpendMicros());
        out.put("max_unknown_micros", props.aux().maxUnknownMicros());
        out.put("in_flight", snap.inFlight());
        out.put("max_attempt_micros", props.aux().maxAttemptMicros());
        out.put("bounded_adapters", props.aux().boundedAdapters());
        out.put("reservation", "each attempt reserves its own ESTIMATED bound (prompt bytes + framing + the enforced output "
                + "cap, at the rates captured for that attempt) - only for the declared adapters and plain text chat with "
                + "per-token pricing; anything else is refused before dispatch. Conditional on a byte-level tokenizer, not a "
                + "universal limit: an observed overrun fences the account");
        out.put("fenced", snap.fenced());
        out.put("fence_reason", snap.fenceReason());
        out.put("billing_owner", "operator");
        return out;
    }

    public record UnfenceRequest(@JsonProperty("reason") String reason) {
    }

    /** Clears an overrun fence after review (review 07, R2). The overrun stays recorded as spent. */
    @PostMapping("/auxiliary/unfence")
    public Map<String, Object> unfence(@RequestBody UnfenceRequest req) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var ledger = auxLedger.getIfAvailable();
        if (ledger == null || !props.aux().enabled()) {
            throw new QualityRefusal(409, "aux_disabled", "the operator account is not enabled");
        }
        if (req == null || req.reason() == null || req.reason().isBlank()) {
            throw new QualityRefusal(400, "reason_required", "clearing a fence needs a reason");
        }
        boolean cleared = ledger.unfence(actor(), req.reason());
        auditor.record("quality.aux.unfence", "QUALITY_AUX_ACCOUNT", null, Map.of("cleared", cleared, "reason", req.reason()));
        return Map.of("cleared", cleared);
    }

    public record ReconcileRequest(@JsonProperty("actual_micros") Long actualMicros, @JsonProperty("note") String note) {
    }

    @PostMapping("/auxiliary/attempts/{id}/reconcile")
    @Transactional
    public Map<String, Object> reconcile(@PathVariable UUID id, @RequestBody ReconcileRequest req) {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var ledger = auxLedger.getIfAvailable();
        if (ledger == null || !props.aux().enabled()) {
            throw new QualityRefusal(503, "quality_disabled", "the auxiliary account is disabled");
        }
        if (req == null || req.actualMicros() == null || req.actualMicros() < 0 || req.note() == null || req.note().isBlank()) {
            throw new QualityRefusal(400, "reconcile_invalid", "actual_micros (>= 0) and a note are required");
        }
        if (!ledger.reconcile(id, req.actualMicros(), req.note())) {
            throw new QualityRefusal(409, "not_unknown", "only an attempt in UNKNOWN state can be reconciled");
        }
        auditor.record("quality.aux.reconcile", "QUALITY_AUX_ATTEMPT", id, Map.of("actual_micros", req.actualMicros(),
                "note", req.note()));
        return Map.of("attempt_id", id, "state", "SETTLED", "actual_micros", req.actualMicros());
    }

    // ── decision-only observation (operator) ───────────────────────────────────────

    @GetMapping("/observation")
    public Map<String, Object> observation() {
        authz.requireAtLeast("admin.quality", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("decision_only", props.observation().decisionOnly());
        out.put("alternative_answers", props.observation().alternativeAnswers());
        var observer = observerProvider.getIfAvailable();
        var alternatives = alternativesProvider.getIfAvailable();
        out.put("recent", observer == null ? List.of() : observer.recent());
        out.put("alternatives_recent", alternatives == null ? List.of() : alternatives.recent());
        out.put("note", "observations change nothing served; alternative answers record cost and status only, never content");
        return out;
    }

    private static Instant instant(String s) {
        try {
            return Instant.parse(s);
        } catch (RuntimeException e) {
            throw new QualityRefusal(400, "window_invalid", "from and to must be ISO-8601 instants");
        }
    }

    @ExceptionHandler(QualityRefusal.class)
    ResponseEntity<Map<String, Object>> refused(QualityRefusal refusal) {
        return ResponseEntity.status(refusal.status()).body(ErrorEnvelope.of(refusal.getMessage(),
                refusal.status() == 403 ? "permission_error" : "invalid_request_error", null, refusal.code()));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────

    private void enabled() {
        if (!props.enabled()) {
            throw new QualityRefusal(503, "quality_disabled", "quality-guarded routing is disabled "
                    + "(pointsman.quality.enabled=false); nothing was written");
        }
    }

    private QualityPolicyService policyService() {
        QualityPolicyService s = policy.getIfAvailable();
        if (s == null) {
            throw new QualityRefusal(503, "quality_disabled", "quality-guarded routing is disabled "
                    + "(pointsman.quality.enabled=false)");
        }
        return s;
    }

    private static String actor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getName() != null ? auth.getName() : "system";
    }

    private static Map<String, Object> validatorView(QualityValidator v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.getId());
        m.put("org_id", v.getOrgId());
        m.put("key_id", v.getKeyId());
        m.put("name", v.getName());
        m.put("rubrics", v.getRubrics());
        m.put("gold_allowed", v.isGoldAllowed());
        m.put("active", v.isActive());
        m.put("created_at", v.getCreatedAt());
        m.put("created_by", v.getCreatedBy());
        return m;
    }

    private static void putIdentities(Map<String, Object> m, QualityEpoch e) {
        try {
            dev.pointsman.gateway.quality.adjudication.EvaluationSpec spec = QualityEpochService.parse(e.getSpec(),
                    dev.pointsman.gateway.quality.adjudication.EvaluationSpec.class, "spec_malformed");
            m.put("corpus_identity", spec.corpusIdentity());
            m.put("execution_identity", spec.executionIdentity());
            m.put("content_bound", spec.contentBound());
        } catch (RuntimeException unreadable) {
            m.put("corpus_identity", null);
            m.put("execution_identity", null);
            m.put("content_bound", false);
        }
    }

    private Map<String, Object> epochView(QualityEpoch e, boolean full) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("profile_id", e.getProfileId());
        m.put("status", e.getStatus().name());
        m.put("spec_sha256", e.getSpecSha256());
        m.put("corpus_sha256", e.getCorpusSha256());
        // A6: the canonical, order-independent identity of the membership (equal for equal corpora whatever the
        // order or schema), the ordered execution identity, and whether task content is bound or only task ids are
        putIdentities(m, e);
        m.put("illustrative", e.isIllustrative());
        m.put("respecified_after_look", e.isRespecifiedAfterLook());
        m.put("prior_looks", e.getPriorLooks());
        m.put("registered_at", e.getRegisteredAt());
        m.put("registered_by", e.getRegisteredBy());
        m.put("adjudicated_at", e.getAdjudicatedAt());
        m.put("result_status", e.getResultStatus());
        m.put("batch_sha256", e.getBatchSha256());
        var gate = latencyGate(e);
        m.put("latency_gate", gate.value());
        m.put("latency_gate_status", gate.status());
        if (full) {
            m.put("spec", epochs.spec(e));
            m.put("result", epochs.result(e));
        }
        return m;
    }

    /** The epoch spec's tail-latency gate, or null when it has none (or the spec does not parse: said nothing, not "none"). */
    private record GateRead(String status, Map<String,Object> value) { }
    private GateRead latencyGate(QualityEpoch e) {
        try {
            var spec = epochs.spec(e);
            var l = spec == null ? null : spec.latency();
            if (l == null) {
                return new GateRead("none", null);
            }
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("quantile", l.quantile());
            g.put("ratio_max", l.ratioMax());
            g.put("max_ms", l.maxMs());
            return new GateRead("declared", g);
        } catch (RuntimeException ex) {
            return new GateRead("unknown", null);
        }
    }

    private static Map<String, Object> versionView(QualityPolicyVersion v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", v.getVersion());
        m.put("status", v.getStatus().name());
        m.put("document_sha256", v.getDocumentSha256());
        m.put("expires_at", v.getExpiresAt());
        m.put("created_at", v.getCreatedAt());
        m.put("created_by", v.getCreatedBy());
        m.put("reason", v.getReason());
        m.put("rollback_of", v.getRollbackOf());
        return m;
    }

    private static Map<String, Object> epochSummary(dev.pointsman.gateway.quality.adjudication.QualityEpochRepository.Summary v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.getId());
        m.put("profile_id", v.getProfileId());
        m.put("status", v.getStatus().name());
        m.put("spec_sha256", v.getSpecSha256());
        m.put("corpus_sha256", v.getCorpusSha256());
        m.put("illustrative", v.getIllustrative());
        m.put("respecified_after_look", v.getRespecifiedAfterLook());
        m.put("prior_looks", v.getPriorLooks());
        m.put("registered_at", v.getRegisteredAt());
        m.put("registered_by", v.getRegisteredBy());
        m.put("adjudicated_at", v.getAdjudicatedAt());
        m.put("result_status", v.getResultStatus());
        m.put("batch_sha256", v.getBatchSha256());
        return m;
    }

    private static Map<String, Object> versionSummary(dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository.Summary v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", v.getVersion());
        m.put("status", v.getStatus().name());
        m.put("document_sha256", v.getDocumentSha256());
        m.put("expires_at", v.getExpiresAt());
        m.put("created_at", v.getCreatedAt());
        m.put("created_by", v.getCreatedBy());
        m.put("reason", v.getReason());
        m.put("rollback_of", v.getRollbackOf());
        return m;
    }
}
