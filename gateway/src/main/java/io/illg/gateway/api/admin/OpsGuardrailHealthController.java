package io.illg.gateway.api.admin;

import io.illg.gateway.tenancy.GatewayUserPrincipal;
import io.illg.gateway.tenancy.Role;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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

    public OpsGuardrailHealthController(OpsGuardrailHealthService service) {
        this.service = service;
    }

    @GetMapping("/guardrails/health")
    public OpsGuardrailHealthService.HealthResponse health(@RequestParam(defaultValue = "24") int hours) {
        requireAdmin();
        return service.health(Math.min(Math.max(1, hours), MAX_WINDOW_HOURS));
    }

    /** Operator-global surface: ADMIN only — reject, don't scope. */
    private static void requireAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        GatewayUserPrincipal actor = auth != null
                && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
        if (actor == null) {
            throw new AccessDeniedException("unauthenticated");
        }
        if (actor.getRole() != Role.ADMIN) {
            throw new AccessDeniedException("guardrail health is an operator-global surface");
        }
    }
}
