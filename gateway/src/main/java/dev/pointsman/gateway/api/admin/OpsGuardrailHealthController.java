package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.Role;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * GR-7 — {@code GET /admin/ops/guardrails/health}: degraded-mode visibility. Which rules failed,
 * WHICH WAY (open = traffic proceeded unchecked; closed = requests blocked by
 * {@code guardrail_unavailable} — different incidents, never one number), by what cause
 * ({@code via}: a MONITOR rule's design vs a configured {@code fail_open_on_error} risk
 * acceptance, exercised), plus external-call latency headroom against each live timeout budget.
 *
 * <p><b>ADMIN-gated, operator-global</b> — unlike the tenant-scoped ops surfaces this page reads
 * the whole estate (global rule config, cluster-wide degradation rows), so a non-ADMIN principal
 * is rejected outright rather than scoped down (the P6a chokepoint idiom, reject form).
 *
 * <p><b>Granularity is server-computed from the range</b> (the P6c discipline): a window ≤ 48h
 * buckets at 3h, longer windows daily; the client sends only {@code hours}, clamped to
 * [1, {@value #MAX_WINDOW_HOURS}].
 */
@RestController
@RequestMapping("/admin/ops")
public class OpsGuardrailHealthController {

    static final int MAX_WINDOW_HOURS = 24 * 30;

    private final OpsGuardrailHealthService service;
    private final ControlPlaneAuthz authz;

    public OpsGuardrailHealthController(OpsGuardrailHealthService service, ControlPlaneAuthz authz) {
        this.service = service;
        this.authz = authz;
    }

    @GetMapping("/guardrails/health")
    public OpsGuardrailHealthService.HealthResponse health(@RequestParam(defaultValue = "24") int hours) {
        // GR-7a ruling preserved: operator-global surface, never summed per tenant.
        authz.requireAtLeast("ops.guardrail-health", TargetKind.ROOT, null,
                dev.pointsman.gateway.core.grant.Role.ADMIN, authz.oldOperatorRule());
        return service.health(Math.min(Math.max(1, hours), MAX_WINDOW_HOURS));
    }

}
