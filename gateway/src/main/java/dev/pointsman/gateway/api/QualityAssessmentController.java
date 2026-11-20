package dev.pointsman.gateway.api;

import dev.pointsman.gateway.api.dto.QualityAssessmentRequest;
import dev.pointsman.gateway.identity.ApiKeyAuthentication;
import dev.pointsman.gateway.quality.QualityEvent;
import dev.pointsman.gateway.quality.QualityEvidenceService;
import dev.pointsman.gateway.quality.QualityOutcome;
import dev.pointsman.gateway.quality.QualityRefusal;
import dev.pointsman.gateway.quality.QualitySource;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * {@code POST /v1/quality/assessments}: evidence about a quality-guarded response, keyed by its
 * {@code X-Quality-Receipt}. Separate from {@code /v1/feedback} on purpose - that endpoint trains the legacy
 * learner with voluntary ratings; this one records typed, source-attributed evidence that never touches a
 * routing posterior.
 *
 * <p>Who may claim what is decided on the server: a {@code trusted_validator} or {@code reviewed_gold} source is
 * accepted only from a key registered as a validator for the organization and rubric; any other key may submit a
 * {@code voluntary} rating at most; a receipt from another organization does not verify. The response says what
 * was STORED. It never claims an effect on routing.
 */
@RestController
@RequestMapping("/v1/quality")
public class QualityAssessmentController {

    private final QualityEvidenceService evidence;

    public QualityAssessmentController(QualityEvidenceService evidence) {
        this.evidence = evidence;
    }

    @PostMapping("/assessments")
    public ResponseEntity<Map<String, Object>> submit(@RequestBody QualityAssessmentRequest req) {
        if (!req.unknownFields().isEmpty()) {
            throw new QualityRefusal(400, "unknown_field", "unknown field(s) " + req.unknownFields().keySet()
                    + ": an assessment is one observation of one decision; weights, counts and posteriors are not "
                    + "accepted");
        }
        QualitySource source = QualitySource.parse(req.source)
                .orElseThrow(() -> new QualityRefusal(400, "source_invalid",
                        "source must be trusted_validator, reviewed_gold or voluntary"));
        QualityOutcome outcome = QualityOutcome.parse(req.outcome)
                .orElseThrow(() -> new QualityRefusal(400, "outcome_invalid", "outcome must be success, failure or unknown"));
        QualityEvent.Lane lane = parseLane(req.lane);
        Instant observedAt = null;
        if (req.observedAt != null) {
            try {
                observedAt = Instant.parse(req.observedAt);
            } catch (DateTimeParseException e) {
                throw new QualityRefusal(400, "observed_at_invalid", "observed_at must be an ISO-8601 instant");
            }
        }
        QualityEvidenceService.Result result = evidence.submit(new QualityEvidenceService.Submission(
                req.receipt, req.rubricId, req.rubricVersion, outcome, Boolean.TRUE.equals(req.severe), source,
                req.externalId, req.revision == null ? 0L : req.revision, lane, req.inclusionProbability,
                req.evidenceRef, observedAt), caller());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", result.disposition().name().toLowerCase(Locale.ROOT));
        body.put("event_id", result.event().getId());
        body.put("namespace", result.event().getSource().namespace().name().toLowerCase(Locale.ROOT));
        body.put("evidence_key", result.event().getEvidenceKey());
        body.put("served_model", result.event().getServedModel());
        body.put("qualification_use", result.event().getSource().namespace() == QualitySource.Namespace.TRUSTED
                ? "eligible for a sealed evaluation batch; not applied to routing by this call"
                : "never used for qualification");
        return ResponseEntity.status(result.disposition() == QualityEvidenceService.Disposition.DUPLICATE ? 200 : 201)
                .body(body);
    }

    @ExceptionHandler(QualityRefusal.class)
    ResponseEntity<Map<String, Object>> refused(QualityRefusal refusal) {
        return ResponseEntity.status(refusal.status()).body(ErrorEnvelope.of(refusal.getMessage(),
                refusal.status() == 429 ? "rate_limit_error" : refusal.status() == 403 ? "permission_error"
                        : "invalid_request_error", null, refusal.code()));
    }

    private static QualityEvent.Lane parseLane(String lane) {
        if (lane == null || lane.isBlank()) {
            return QualityEvent.Lane.NONE;
        }
        return switch (lane.trim().toLowerCase(Locale.ROOT)) {
            case "audit" -> QualityEvent.Lane.AUDIT;
            case "investigation" -> QualityEvent.Lane.INVESTIGATION;
            case "none" -> QualityEvent.Lane.NONE;
            default -> throw new QualityRefusal(400, "lane_invalid", "lane must be audit, investigation or none");
        };
    }

    private static QualityEvidenceService.Caller caller() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof ApiKeyAuthentication aka && aka.identity() != null) {
            return new QualityEvidenceService.Caller(aka.identity().keyId(), aka.identity().orgId());
        }
        return null;
    }
}
