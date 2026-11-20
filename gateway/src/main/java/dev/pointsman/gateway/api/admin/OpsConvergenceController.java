package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.api.admin.OpsConvergenceQueryService.Bucket;
import dev.pointsman.gateway.api.admin.OpsConvergenceQueryService.Granularity;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.GatewayUserPrincipal;
import dev.pointsman.gateway.tenancy.Role;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import org.springframework.data.domain.Sort;
import java.util.UUID;

/**
 * P6c — {@code GET /admin/ops/convergence}: how routing evolves per workload over time. The third
 * Learning surface: P6a is the per-decision history, P6b the belief this instant, this is the trend —
 * share-of-traffic per arm per bucket (convergence reads as one band widening), settled-only mean
 * reward, and the explore/exploit mix. DISPLAY-ONLY, on-demand (probe-proven; no rollup).
 *
 * <p><b>Scoping (M-CROSS-ORG-ISOLATION)</b> — the P6a chokepoint verbatim: an ADMIN reads
 * cross-tenant or narrows with {@code ?org=}; a TENANT_ADMIN/VIEWER is pinned to their own org and a
 * client-supplied {@code ?org=} is ignored. A static-strategy tenant aggregates zero rows and gets
 * the designed empty state, not a blank chart.
 *
 * <p><b>Granularity is server-computed from the range</b> (Ruling: adaptive buckets): a range of
 * ≤ 2 days buckets hourly, anything longer buckets daily. The client sends only {@code days}
 * (clamped to [1, 30] — 30 days is the retention bound); the unit is a server-side whitelist, so no
 * client text ever reaches {@code date_trunc}.
 *
 * <p><b>Disclosures (Ruling C, carried from P6a)</b> — {@code sample_rate} (< 1.0 ⇒ every share and
 * count on this surface is an estimate, and the UI says so) and {@code dropped_total} (bounded-writer
 * drops, cumulative since boot). <b>No regret field exists</b> (Ruling E) — see the query service.
 */
@RestController
@RequestMapping("/admin/ops")
public class OpsConvergenceController {

    private static final int MAX_RANGE_DAYS = 30;   // the decision_log retention bound
    private static final int HOURLY_AT_OR_BELOW_DAYS = 2;

    private final OpsConvergenceQueryService query;
    private final MeterRegistry meters;
    private final double sampleRate;
    private final ControlPlaneAuthz authz;

    public OpsConvergenceController(OpsConvergenceQueryService query, MeterRegistry meters, ControlPlaneAuthz authz,
                                    @Value("${pointsman.decision-log.sample-rate:1.0}") double sampleRate) {
        this.query = query;
        this.meters = meters;
        this.authz = authz;
        this.sampleRate = sampleRate;
    }

    @GetMapping("/convergence")
    public ConvergenceResponse convergence(
            @RequestParam(defaultValue = "12") int days,
            @RequestParam(name = "task_type", required = false) String taskType,
            @RequestParam(required = false) UUID org) {

        int boundedDays = Math.min(Math.max(1, days), MAX_RANGE_DAYS);
        Granularity granularity = boundedDays <= HOURLY_AT_OR_BELOW_DAYS ? Granularity.HOUR : Granularity.DAY;
        String task = taskType != null && !taskType.isBlank() ? taskType.trim() : null;

        UUID orgScope = resolveOrgScope(org);
        // CORE-4 closing: today this seam call is EVIDENCE, not the protection - the old
        // evaluation admits any authenticated control-plane role, and the thing actually
        // keeping tenants apart is the server-injected query scope (untouched; two mechanisms
        // beat one). It becomes protection at the flip: a null resolved scope targets the
        // ROOT with an ADMIN floor (the ruled degradation), refusing grantless principals.
        authz.requireAtLeast("ops.convergence",
                orgScope == null ? TargetKind.ROOT : TargetKind.ORG, orgScope,
                orgScope == null ? dev.pointsman.gateway.core.grant.Role.ADMIN
                        : dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldAnyRoleRule(Role.ADMIN, Role.TENANT_ADMIN, Role.VIEWER));
        List<Bucket> items = query.aggregate(orgScope, task, granularity, boundedDays);
        return new ConvergenceResponse(boundedDays, granularity.toString(), items,
                new OpsDecisionController.Disclosures(sampleRate, droppedTotal()));
    }

    @GetMapping("/convergence/page")
    public java.util.Map<String,Object> page(@RequestParam(defaultValue="12") int days,
            @RequestParam(name="task_type",required=false) String taskType, @RequestParam(required=false) UUID org,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="100") int size,
            @RequestParam(defaultValue="") String search) {
        AdminPaging.browse(page,size,search,Sort.unsorted());
        if (days<1 || days>30 || taskType != null && taskType.length()>200) throw dev.pointsman.gateway.tenancy.AdminException.badRequest("Invalid convergence range or task");
        UUID scope=resolveOrgScope(org);
        if (scope == null && principal().getRole() != Role.ADMIN) throw new AccessDeniedException("no tenant scope");
        authz.requireAtLeast("ops.convergence",scope==null?TargetKind.ROOT:TargetKind.ORG,scope,
                scope==null?dev.pointsman.gateway.core.grant.Role.ADMIN:dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldAnyRoleRule(Role.ADMIN,Role.TENANT_ADMIN,Role.VIEWER));
        Granularity granularity=days<=HOURLY_AT_OR_BELOW_DAYS?Granularity.HOUR:Granularity.DAY;
        var result=query.aggregatePage(scope,taskType==null||taskType.isBlank()?null:taskType.strip(),granularity,days,page,size,search);
        return java.util.Map.of("items",result.items(),"total",result.total(),"page",page,"size",size,"range_days",days,
                "granularity",granularity.toString(),"disclosures",new OpsDecisionController.Disclosures(sampleRate,droppedTotal()));
    }

    /** The isolation chokepoint — identical to P6a's: ADMIN cross-tenant (or explicit narrow), others pinned. */
    private UUID resolveOrgScope(UUID clientOrg) {
        GatewayUserPrincipal actor = principal();
        if (actor == null) {
            throw new AccessDeniedException("unauthenticated");
        }
        if (actor.getRole() == Role.ADMIN) {
            return clientOrg;
        }
        return actor.getOrgId();              // server-injected; a client-supplied org is ignored
    }

    private long droppedTotal() {
        return (long) meters.find("gateway.decision_log.dropped").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    private static GatewayUserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
    }

    // ── wire shape ───────────────────────────────────────────────────────────────────

    public record ConvergenceResponse(
            @JsonProperty("range_days") int rangeDays,
            String granularity,
            List<Bucket> items,
            OpsDecisionController.Disclosures disclosures) { }
}
