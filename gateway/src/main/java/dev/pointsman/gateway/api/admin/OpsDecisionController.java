package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.api.admin.OpsDecisionQueryService.DecisionPage;
import dev.pointsman.gateway.api.admin.OpsDecisionQueryService.DecisionRow;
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

import org.springframework.data.domain.Sort;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * P6a — {@code GET /admin/ops/decisions}: the learning feed's data plane. One routing decision per
 * row from {@code decision_log}, newest first, with the belief snapshot + reward breakdown the
 * detail drawer renders. DISPLAY-ONLY — the propensity log is analytics, never operational state.
 *
 * <p><b>Scoping (Ruling A + M-CROSS-ORG-ISOLATION)</b>: an ADMIN reads all decisions — including
 * the null-tenant static-strategy rows (an operator auditing all routing wants them) — or narrows
 * with {@code ?org=}. A TENANT_ADMIN/VIEWER is pinned to their own {@code principal.orgId}
 * (server-injected; a client-supplied {@code org} is ignored), which naturally scopes to
 * bandit-routed traffic: static rows carry no tenant, and a tenant on a static strategy sees the
 * designed empty state, not silently-dropped rows.
 *
 * <p><b>Disclosures (Ruling C — hard requirements)</b>: the page carries {@code sample_rate}
 * (below 1.0 the table is a sample and counts are estimates) and {@code dropped_total} (the
 * bounded-writer's counted drops, CUMULATIVE SINCE BOOT — the counter has no window, and the UI
 * labels it that way rather than inventing one).
 */
@RestController
@RequestMapping("/admin/ops")
public class OpsDecisionController {

    private static final Set<String> PROVENANCES = Set.of("posterior", "exploration_floor", "uniform_prior", "cost");
    private static final Set<String> STRATEGIES = Set.of("bandit", "lints");

    private final OpsDecisionQueryService query;
    private final MeterRegistry meters;
    private final double sampleRate;
    private final ControlPlaneAuthz authz;

    public OpsDecisionController(OpsDecisionQueryService query, MeterRegistry meters, ControlPlaneAuthz authz,
                                 @Value("${pointsman.decision-log.sample-rate:1.0}") double sampleRate) {
        this.query = query;
        this.meters = meters;
        this.authz = authz;
        this.sampleRate = sampleRate;
    }

    @GetMapping("/decisions")
    public DecisionFeedResponse decisions(
            @RequestParam(required = false) String provenance,
            @RequestParam(name = "task_type", required = false) String taskType,
            @RequestParam(required = false) String strategy,
            @RequestParam(required = false) UUID org,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {

        // Whitelist the structural filters — an unknown value falls to "no filter", never into SQL.
        String prov = provenance != null && PROVENANCES.contains(provenance) ? provenance : null;
        String strat = strategy != null && STRATEGIES.contains(strategy) ? strategy : null;
        String task = taskType != null && !taskType.isBlank() ? taskType.trim() : null;
        int boundedPage = Math.max(0, page);
        int boundedSize = Math.min(Math.max(1, size), AdminPaging.MAX_PAGE_SIZE);

        UUID orgScope = resolveOrgScope(org);
        // CORE-4 closing: today this seam call is EVIDENCE, not the protection - the old
        // evaluation admits any authenticated control-plane role, and the thing actually
        // keeping tenants apart is the server-injected query scope (untouched; two mechanisms
        // beat one). It becomes protection at the flip: a null resolved scope targets the
        // ROOT with an ADMIN floor (the ruled degradation), refusing grantless principals.
        authz.requireAtLeast("ops.decisions",
                orgScope == null ? TargetKind.ROOT : TargetKind.ORG, orgScope,
                orgScope == null ? dev.pointsman.gateway.core.grant.Role.ADMIN
                        : dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldAnyRoleRule(Role.ADMIN, Role.TENANT_ADMIN, Role.VIEWER));
        DecisionPage result = query.page(orgScope, prov, task, strat, boundedPage, boundedSize);
        return new DecisionFeedResponse(result.items(), result.page(), result.size(),
                result.totalItems(), result.totalPages(),
                new Disclosures(sampleRate, droppedTotal()));
    }

    @GetMapping("/decisions/page")
    public DecisionFeedResponse metadata(@RequestParam(required=false) String provenance,@RequestParam(name="task_type",required=false) String task,
            @RequestParam(required=false) String strategy,@RequestParam(required=false) UUID org,
            @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size) {
        AdminPaging.browse(page,size,task==null?"":task,Sort.unsorted());
        if(provenance!=null&&!PROVENANCES.contains(provenance)||strategy!=null&&!STRATEGIES.contains(strategy)) throw dev.pointsman.gateway.tenancy.AdminException.badRequest("Unknown decision filter");
        UUID scope=authorizedScope(org);
        var p=query.metadataPage(scope,provenance,task==null||task.isBlank()?null:task.strip(),strategy,page,size);
        return new DecisionFeedResponse(p.items(),p.page(),p.size(),p.totalItems(),p.totalPages(),new Disclosures(sampleRate,droppedTotal()));
    }
    @GetMapping("/decisions/entry")
    public DecisionRow exact(@RequestParam String id,@RequestParam(required=false) UUID org) {
        if(id.isBlank()||id.length()>255) throw dev.pointsman.gateway.tenancy.AdminException.badRequest("Invalid decision ID");
        return query.exact(authorizedScope(org),id).orElseThrow(()->dev.pointsman.gateway.tenancy.AdminException.notFound("unknown decision"));
    }
    private UUID authorizedScope(UUID org) {
        UUID scope=resolveOrgScope(org);
        if(scope==null&&principal().getRole()!=Role.ADMIN) throw new AccessDeniedException("no tenant scope");
        authz.requireAtLeast("ops.decisions",scope==null?TargetKind.ROOT:TargetKind.ORG,scope,
                scope==null?dev.pointsman.gateway.core.grant.Role.ADMIN:dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldAnyRoleRule(Role.ADMIN,Role.TENANT_ADMIN,Role.VIEWER));
        return scope;
    }

    /** The isolation chokepoint — identical to 3b's: ADMIN cross-tenant (or explicit narrow), others pinned. */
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

    /** The bounded-writer's counted drops, summed across reason tags. Cumulative since boot. */
    private long droppedTotal() {
        return (long) meters.find("gateway.decision_log.dropped").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    private static GatewayUserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
    }

    // ── wire shapes ──────────────────────────────────────────────────────────────

    public record Disclosures(
            @JsonProperty("sample_rate") double sampleRate,
            @JsonProperty("dropped_total") long droppedTotal) { }

    public record DecisionFeedResponse(
            List<DecisionRow> items,
            int page,
            int size,
            @JsonProperty("total_items") long totalItems,
            @JsonProperty("total_pages") int totalPages,
            Disclosures disclosures) { }
}
