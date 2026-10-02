package dev.pointsman.gateway.quality.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.quality.EvidenceKeys;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.QualityReceipt;
import dev.pointsman.gateway.quality.QualityReceiptSeal;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.strategy.RoutingStrategies;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The two places the request path meets quality-guarded routing outside the router:
 * <ul>
 *   <li>{@link #governs}: a route key that names a quality-guarded group is served with the response cache
 *       BYPASSED (no read, no write, no coalescing). A cached answer carries no profile, policy or evidence
 *       provenance, so replaying one would serve an answer the policy never vetted.</li>
 *   <li>{@link #disclose}: once the served attempt is final (after any fallback), classify the SERVED model
 *       against the decision's boundary and say so - {@code X-Quality-Route} - and issue the signed
 *       {@code X-Quality-Receipt} that later evidence must cite. A served model outside the boundary is a
 *       routing bug: it is counted and logged as an invariant breach and gets no receipt.</li>
 * </ul>
 */
@Component
public class QualityServeDisclosure {

    private static final Logger log = LoggerFactory.getLogger(QualityServeDisclosure.class);

    private final QualityProperties props;
    private final ObjectProvider<RoutingProperties> routing;
    private final QualityReceiptSeal seal;
    private final MeterRegistry meters;

    public QualityServeDisclosure(QualityProperties props, ObjectProvider<RoutingProperties> routing,
                                  QualityReceiptSeal seal, MeterRegistry meters) {
        this.props = props;
        this.routing = routing;
        this.seal = seal;
        this.meters = meters;
    }

    public boolean governs(String routeKey) {
        if (!props.enabled() || routeKey == null) {
            return false;
        }
        RoutingProperties rp = routing.getIfAvailable();
        RoutingProperties.ModelGroup g = rp == null || rp.groups() == null ? null : rp.groups().get(routeKey);
        return g != null && RoutingStrategies.QUALITY_GUARDED.equals(RoutingStrategies.canonical(g.strategy()));
    }

    /** The audit lane, when the operator enabled it (absent otherwise). */
    private volatile dev.pointsman.gateway.quality.audit.QualityAuditService audit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAudit(dev.pointsman.gateway.quality.audit.QualityAuditService audit) {
        this.audit = audit;
    }

    /** (group, profile id) -> the evaluation-pipeline digest of the profile that is serving, or null if unknown. */
    private volatile java.util.function.BiFunction<String, String, String> pipelineOf = (g, p) -> null;

    public void setPipelineOf(java.util.function.BiFunction<String, String, String> pipelineOf) {
        this.pipelineOf = pipelineOf;
    }

    public void disclose(HttpServletResponse resp, RoutingOutcome.Capture capture, String servedModel,
                         IdentityBundle bundle, RegistrySnapshot snapshot) {
        disclose(resp, capture, servedModel, bundle, snapshot, null);
    }

    /** {@code response} is the served answer when it exists here (synchronous paths); a stream passes null. */
    public void disclose(HttpServletResponse resp, RoutingOutcome.Capture capture, String servedModel,
                         IdentityBundle bundle, RegistrySnapshot snapshot,
                         dev.pointsman.gateway.api.dto.ChatCompletionResponse response) {
        if (capture == null || !(capture.routeConstraint() instanceof QualityRouteConstraint q) || servedModel == null) {
            return;
        }
        String state = q.classify(servedModel);
        if ("outside".equals(state)) {
            meters.counter("pointsman.quality.boundary_breach").increment();
            log.error("QUALITY BOUNDARY BREACH: group '{}' served model '{}' outside its qualified set and baseline "
                    + "chain (policy {}, profile {}) - a routing bug escaped the constraint", q.group(), servedModel,
                    q.policyVersion(), q.profileId());
            resp.setHeader("X-Quality-Route", "outside; policy=" + q.policyVersion());
            return;
        }
        StringBuilder h = new StringBuilder(state).append("; profile=").append(q.profileId())
                .append("; policy=").append(q.policyVersion());
        if ("baseline".equals(state)) {
            h.append("; reason=").append(q.qualified().isEmpty() ? q.baselineReason() : "fallback_to_baseline");
        }
        resp.setHeader("X-Quality-Route", h.toString());
        meters.counter("pointsman.quality.served", "state", state).increment();
        if (bundle == null || bundle.orgId() == null || !seal.available()) {
            return;   // no organization to bind evidence to (anonymous or keyless): no receipt, said by its absence
        }
        String registryDigest = RegistryDigests.of(snapshot == null ? null : snapshot.entry(servedModel));
        String servingKey = EvidenceKeys.servingKey(bundle.orgId(), q.profileId(), q.profileDigest(), servedModel,
                q.versionOf(servedModel), registryDigest, q.pipelineDigest());
        seal.seal(new QualityReceipt(q.decisionId(), bundle.orgId(), servedModel, q.profileId(), q.policyVersion(),
                        servingKey, state, System.currentTimeMillis()))
                .ifPresent(r -> resp.setHeader("X-Quality-Receipt", r));
        var lane = audit;
        if (lane != null && lane.enabled()) {
            // Decided NOW, before any outcome exists; the application's validator learns the decision is in the
            // audit sample (it must label it, or the sealed cohort is incomplete).
            lane.select(() -> new dev.pointsman.gateway.quality.audit.QualityAuditService.Ticket(java.util.UUID.randomUUID(),
                            bundle.orgId(), q.decisionId(), q.profileId(), q.policyVersion(), servedModel, 0.0,
                            java.time.Instant.now(), q.rubricId(), q.rubricVersion(), servingKey,
                            lane.wantsPayload() && response != null ? payloadOf(q, servedModel, capture, response) : null,
                            // R5: what ACTUALLY served, captured now - sealing compares it with what was evaluated
                            registryDigest, pipelineOf.apply(q.group(), q.profileId())))
                    .ifPresent(p -> resp.setHeader("X-Quality-Audit", "selected; lane=audit; p=" + p));
        }
    }

    private dev.pointsman.gateway.quality.judge.EvidencePayload payloadOf(QualityRouteConstraint q, String servedModel,
                                                                         RoutingOutcome.Capture capture,
                                                                         dev.pointsman.gateway.api.dto.ChatCompletionResponse response) {
        String answer = response.choices() == null || response.choices().isEmpty()
                || response.choices().get(0).message() == null ? "" : response.choices().get(0).message().content();
        return dev.pointsman.gateway.quality.judge.EvidencePayload.capture(q.decisionId(), servedModel, q.rubricId(),
                q.rubricVersion(), capture.constrainedRequestMessages(), answer, null, props.judge().maxEvidenceChars());
    }
}
