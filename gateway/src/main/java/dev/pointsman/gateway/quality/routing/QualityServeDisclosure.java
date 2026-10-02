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

    public void disclose(HttpServletResponse resp, RoutingOutcome.Capture capture, String servedModel,
                         IdentityBundle bundle, RegistrySnapshot snapshot) {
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
    }
}
