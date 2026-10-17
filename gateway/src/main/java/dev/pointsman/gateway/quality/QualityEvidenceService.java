package dev.pointsman.gateway.quality;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Ingests quality assessments: verifies the receipt as the submitting organization, authorizes the claimed source
 * against the registered validators, and stores ONE raw event per identity and revision - idempotently, and
 * without ever editing an earlier row. What the gateway knows about the served request (model, profile, policy,
 * serving key) comes from the signed receipt, never from the request body.
 *
 * <p>Storing is not learning: nothing here touches a routing posterior or the legacy reward path. Labels are derived
 * on read ({@link QualityLabels}), and online evidence supports qualification only through a sealed batch.
 */
@Service
public class QualityEvidenceService {

    /** A submitted assessment, already parsed from the wire. */
    public record Submission(String receipt, String rubricId, String rubricVersion, QualityOutcome outcome,
                             boolean severe, QualitySource source, String externalId, long revision,
                             QualityEvent.Lane lane, Double inclusionProbability, String evidenceRef,
                             Instant observedAt) {
    }

    /** The authenticated caller. */
    public record Caller(UUID keyId, UUID orgId) {
    }

    public enum Disposition { CREATED, DUPLICATE, SUPERSEDED }

    public record Result(Disposition disposition, QualityEvent event) {
    }

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final long MAX_REVISION = (1L << 53) - 1;

    private final QualityEventRepository events;
    private final QualityValidatorRepository validators;
    private final QualityReceiptSeal seal;
    private final QualityProperties props;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;
    private final Cache<UUID, AtomicInteger> windows;
    private final java.util.function.LongSupplier clock;

    @org.springframework.beans.factory.annotation.Autowired
    public QualityEvidenceService(QualityEventRepository events, QualityValidatorRepository validators,
                                  QualityReceiptSeal seal, QualityProperties props, MeterRegistry meters,
                                  TransactionTemplate tx) {
        this(events, validators, seal, props, meters, tx, System::currentTimeMillis);
    }

    QualityEvidenceService(QualityEventRepository events, QualityValidatorRepository validators,
                           QualityReceiptSeal seal, QualityProperties props, MeterRegistry meters,
                           TransactionTemplate tx, java.util.function.LongSupplier clock) {
        this.events = events;
        this.validators = validators;
        this.seal = seal;
        this.props = props;
        this.meters = meters;
        this.tx = tx;
        this.clock = clock;
        // Per-instance, per-key minute windows; bounded so a flood of keys cannot grow memory without limit.
        this.windows = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(1)).maximumSize(100_000).build();
    }

    /**
     * The cost sampler, told about each NEW first-revision label so a {@code selection: cost} profile with a
     * {@code feedback_floor} can stop choosing a qualified model whose labels show it below that floor. Absent when
     * quality routing is off. It only ever narrows a qualified set, for the labelling organisation's own profile.
     */
    private volatile dev.pointsman.gateway.quality.routing.QualityCostSelector costSelector;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCostSelector(dev.pointsman.gateway.quality.routing.QualityCostSelector costSelector) {
        this.costSelector = costSelector;
    }

    public Result submit(Submission s, Caller caller) {
        if (!props.enabled()) {
            throw refuse(503, "quality_disabled", "quality-guarded routing is not enabled on this gateway");
        }
        if (caller == null || caller.keyId() == null || caller.orgId() == null) {
            throw refuse(403, "caller_not_identified", "quality evidence requires an API key that belongs to an organization");
        }
        if (!admit(caller.keyId())) {
            throw refuse(429, "rate_limited", "quality evidence rate limit exceeded: max "
                    + props.submissionsPerMinute() + " per minute per key on this instance");
        }
        validateShape(s);
        QualityReceiptSeal.Opened opened = seal.open(s.receipt(), caller.orgId(), clock.getAsLong());
        switch (opened.verdict()) {
            case OK -> { }
            case EXPIRED -> throw refuse(422, "receipt_expired", "the receipt is outside the late-evidence window ("
                    + props.receiptTtlHours() + " h); expired evidence is not accepted");
            case BAD_SIGNATURE -> throw refuse(403, "receipt_not_for_this_organization",
                    "the receipt does not verify for the submitting organization");
            default -> throw refuse(400, "receipt_malformed", "receipt is missing or malformed");
        }
        QualityReceipt receipt = opened.receipt();

        String sourceIdentity;
        QualityEvent.Lane lane = s.lane();
        switch (s.source()) {
            case TRUSTED_VALIDATOR, REVIEWED_GOLD -> {
                QualityValidator v = validators.findByOrgIdAndKeyId(caller.orgId(), caller.keyId())
                        .filter(QualityValidator::isActive)
                        .orElseThrow(() -> refuse(403, "source_not_authorized",
                                "this key is not a registered validator for the organization; only registered "
                                        + "validators may submit " + s.source().wire()));
                if (!v.mayAssess(s.rubricId())) {
                    throw refuse(403, "rubric_not_authorized", "this validator is not registered for rubric "
                            + s.rubricId());
                }
                if (s.source() == QualitySource.REVIEWED_GOLD && !v.isGoldAllowed()) {
                    throw refuse(403, "source_not_authorized", "this validator may not submit reviewed_gold");
                }
                sourceIdentity = v.getId().toString();
            }
            case VOLUNTARY -> {
                sourceIdentity = caller.keyId().toString();
                lane = QualityEvent.Lane.VOLUNTARY;
            }
            default -> throw refuse(403, "source_not_authorized",
                    "judge_proxy evidence is produced inside the gateway and cannot be submitted over the API");
        }

        String evidenceKey = EvidenceKeys.evidenceKey(receipt.servingKey(), s.rubricId(), s.rubricVersion(),
                s.source().namespace(), s.source().namespace() == QualitySource.Namespace.VOLUNTARY ? "voluntary"
                        : sourceIdentity);
        Instant observed = s.observedAt() == null ? Instant.ofEpochMilli(clock.getAsLong()) : s.observedAt();
        String payloadHash = EvidenceKeys.sha256("quality-event-payload/v1", receipt.decisionId(),
                receipt.servedModel(), receipt.servingKey(), s.rubricId(), s.rubricVersion(), s.outcome().name(),
                Boolean.toString(s.severe()), lane.name(), String.valueOf(s.inclusionProbability()),
                String.valueOf(s.evidenceRef()), s.observedAt() == null ? "unset" : s.observedAt().toString());
        QualityEvent.Lane laneFinal = lane;
        try {
            Result r = tx.execute(status -> store(caller, s, receipt, sourceIdentity, laneFinal, evidenceKey,
                    payloadHash, observed));
            meters.counter("pointsman.quality.evidence", "source", s.source().wire(),
                    "disposition", r.disposition().name().toLowerCase(java.util.Locale.ROOT)).increment();
            var cs = costSelector;
            if (cs != null && r.disposition() == Disposition.CREATED && r.event() != null
                    && r.event().getStatus() == QualityEvent.Status.OBSERVED && s.revision() == 0
                    && receipt.profileId() != null && s.outcome() != QualityOutcome.UNKNOWN) {
                cs.labelled(receipt.orgId(), receipt.profileId(), receipt.servedModel(),
                        s.outcome() == QualityOutcome.SUCCESS);
            }
            return r;
        } catch (DataIntegrityViolationException race) {
            // A concurrent post of the same identity won the insert: answer as that row says.
            return tx.execute(status -> existing(caller, s, sourceIdentity, payloadHash)
                    .orElseThrow(() -> race));
        }
    }

    private Result store(Caller caller, Submission s, QualityReceipt receipt, String sourceIdentity,
                         QualityEvent.Lane lane, String evidenceKey, String payloadHash, Instant observed) {
        Optional<Result> prior = existing(caller, s, sourceIdentity, payloadHash);
        if (prior.isPresent()) {
            return prior.get();
        }
        Long newest = events.maxRevision(caller.orgId(), s.source(), sourceIdentity, s.externalId());
        QualityEvent.Status status = newest != null && newest > s.revision() ? QualityEvent.Status.SUPERSEDED
                : s.outcome() == QualityOutcome.UNKNOWN ? QualityEvent.Status.UNKNOWN : QualityEvent.Status.OBSERVED;
        QualityEvent saved = events.saveAndFlush(new QualityEvent(caller.orgId(), s.source(), sourceIdentity,
                s.externalId(), s.revision(), receipt.decisionId(), receipt.servedModel(), receipt.profileId(),
                receipt.policyVersion(), receipt.servingKey(), evidenceKey, s.rubricId(), s.rubricVersion(),
                s.outcome(), s.severe(), status, lane, s.inclusionProbability(), s.evidenceRef(), payloadHash,
                observed, Instant.ofEpochMilli(clock.getAsLong())));
        return new Result(status == QualityEvent.Status.SUPERSEDED ? Disposition.SUPERSEDED : Disposition.CREATED, saved);
    }

    private Optional<Result> existing(Caller caller, Submission s, String sourceIdentity, String payloadHash) {
        return events.findByOrgIdAndSourceAndSourceIdentityAndExternalIdAndRevision(caller.orgId(), s.source(),
                sourceIdentity, s.externalId(), s.revision()).map(e -> {
                    if (!e.getPayloadHash().equals(payloadHash)) {
                        throw refuse(409, "conflicting_revision", "this assessment identity and revision was "
                                + "already recorded with a different payload; submit a new revision instead");
                    }
                    return new Result(Disposition.DUPLICATE, e);
                });
    }

    private void validateShape(Submission s) {
        if (s.receipt() == null || s.receipt().isBlank()) {
            throw refuse(400, "receipt_missing", "receipt is required");
        }
        if (s.rubricId() == null || !TOKEN.matcher(s.rubricId()).matches()
                || s.rubricVersion() == null || !TOKEN.matcher(s.rubricVersion()).matches()) {
            throw refuse(400, "rubric_invalid", "rubric_id and rubric_version are required tokens of at most 128 "
                    + "characters [A-Za-z0-9._:-]");
        }
        if (s.externalId() == null || !TOKEN.matcher(s.externalId()).matches()) {
            throw refuse(400, "external_id_invalid", "external_id is a required token of at most 128 characters");
        }
        if (s.outcome() == null) {
            throw refuse(400, "outcome_invalid", "outcome must be success, failure or unknown");
        }
        if (s.source() == null) {
            throw refuse(400, "source_invalid", "source must be trusted_validator, reviewed_gold or voluntary");
        }
        if (s.revision() < 0 || s.revision() > MAX_REVISION) {
            throw refuse(400, "revision_invalid", "revision must be in [0, 2^53-1]");
        }
        if (s.severe() && s.outcome() != QualityOutcome.FAILURE) {
            throw refuse(400, "severe_without_failure", "severe applies only to a failure");
        }
        if (s.lane() == null) {
            throw refuse(400, "lane_invalid", "lane must be audit, investigation or none");
        }
        Double p = s.inclusionProbability();
        if (p != null && (!Double.isFinite(p) || p <= 0.0 || p > 1.0)) {
            throw refuse(400, "inclusion_probability_invalid", "inclusion_probability must be a finite value in (0, 1]");
        }
        if (p != null && s.lane() != QualityEvent.Lane.AUDIT) {
            throw refuse(400, "inclusion_probability_invalid", "inclusion_probability is meaningful only for the "
                    + "audit lane, whose selection was decided before the outcome");
        }
        String ref = s.evidenceRef();
        if (ref != null && (ref.length() > props.maxEvidenceRefChars() || ref.chars().anyMatch(Character::isISOControl))) {
            throw refuse(400, "evidence_ref_invalid", "evidence_ref is an opaque reference of at most "
                    + props.maxEvidenceRefChars() + " characters without control characters - never a payload");
        }
        if (s.observedAt() != null && s.observedAt().toEpochMilli() > clock.getAsLong() + 300_000L) {
            throw refuse(400, "observed_at_invalid", "observed_at is in the future");
        }
    }

    private boolean admit(UUID keyId) {
        AtomicInteger used = windows.get(keyId, k -> new AtomicInteger());
        return used.incrementAndGet() <= props.submissionsPerMinute();
    }

    /**
     * Records a JUDGE verdict produced inside the gateway (audit lane) as PROXY evidence. Not reachable from the API;
     * the facts come from the audit ticket built at serve time, not from a submitter. Idempotent: the audit job id is
     * the external id, so a re-run of the same job is a duplicate, never a second label.
     */
    public void recordJudgeProxy(UUID orgId, String decisionId, String servedModel, String profileId, Long policyVersion,
                                 String servingKey, String rubricId, String rubricVersion, QualityOutcome outcome,
                                 boolean severe, String jobId, double inclusionProbability, String judgeIdentity) {
        // The evaluator IS part of what the proxy evidence means: a different judge model is a different key.
        String identity = "judge:" + judgeIdentity;
        String evidenceKey = EvidenceKeys.evidenceKey(servingKey, rubricId, rubricVersion, QualitySource.Namespace.PROXY,
                identity);
        String hash = EvidenceKeys.sha256("quality-event-payload/v1", decisionId, servedModel, servingKey, rubricId,
                rubricVersion, outcome.name(), Boolean.toString(severe), "AUDIT", String.valueOf(inclusionProbability),
                identity, "unset");
        Instant now = Instant.ofEpochMilli(clock.getAsLong());
        try {
            tx.executeWithoutResult(status -> {
                if (events.findByOrgIdAndSourceAndSourceIdentityAndExternalIdAndRevision(orgId, QualitySource.JUDGE_PROXY,
                        identity, jobId, 0).isPresent()) {
                    return;
                }
                events.saveAndFlush(new QualityEvent(orgId, QualitySource.JUDGE_PROXY, identity, jobId, 0, decisionId,
                        servedModel, profileId, policyVersion, servingKey, evidenceKey, rubricId, rubricVersion, outcome,
                        severe && outcome == QualityOutcome.FAILURE,
                        outcome == QualityOutcome.UNKNOWN ? QualityEvent.Status.UNKNOWN : QualityEvent.Status.OBSERVED,
                        QualityEvent.Lane.AUDIT, inclusionProbability, null, hash, now, now));
            });
            meters.counter("pointsman.quality.evidence", "source", "judge_proxy", "disposition", "created").increment();
        } catch (DataIntegrityViolationException duplicate) {
            meters.counter("pointsman.quality.evidence", "source", "judge_proxy", "disposition", "duplicate").increment();
        }
    }

    /** Derived labels and independent counts for one evidence key (bounded read). */
    public Map<QualitySource.Namespace, QualityLabels.Counts> counts(UUID orgId, String evidenceKey, int maxEvents) {
        List<QualityEvent> rows = events.findByOrgIdAndEvidenceKeyOrderByIdAsc(orgId, evidenceKey,
                org.springframework.data.domain.PageRequest.of(0, maxEvents));
        return QualityLabels.count(QualityLabels.derive(rows));
    }

    private QualityRefusal refuse(int status, String code, String message) {
        meters.counter("pointsman.quality.evidence.refused", "reason", code).increment();
        return new QualityRefusal(status, code, message);
    }
}
