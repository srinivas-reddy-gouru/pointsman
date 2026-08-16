package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.api.admin.OpsSpendQueryService.OpsSpendPage;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.GatewayUserPrincipal;
import dev.pointsman.gateway.tenancy.Role;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

/**
 * Slice 3b — {@code GET /admin/ops/spend}: the "Budget usage" flat ops view's data plane. Spend against
 * effective budget across the estate, one entity type at a time, for the most recent rolled-up window.
 * Reads {@link OpsSpendQueryService} (the 3a {@code budget_rollup}); DISPLAY-ONLY, never the enforcement
 * path. The {@code /admin/**} chain already restricts this to {ADMIN, TENANT_ADMIN, VIEWER}; VIEWER is
 * included deliberately — the same org-scoped spend read {@code ObserveAnalyticsController} already grants.
 *
 * <p><b>M-CROSS-ORG-ISOLATION (the correctness core)</b>: the {@code org_id} filter is SERVER-INJECTED.
 * An ADMIN (operator) sees every tenant, or narrows with an explicit {@code ?org=}; a TENANT_ADMIN/VIEWER
 * is pinned to their OWN {@code principal.orgId} and any client-supplied {@code org} is ignored. A dropped
 * predicate here doesn't leak rows quietly — it shows another tenant's spend. The mutation that honors the
 * client {@code org} for a non-ADMIN is the red pin.
 */
@RestController
@RequestMapping("/admin/ops")
public class OpsSpendController {

    private static final Set<String> ENTITY_TYPES = Set.of("ORG", "APP", "USER", "KEY");
    private static final Set<String> FILTERS = Set.of("all", "over", "near", "uncapped");
    private static final Set<String> SORTS = Set.of("util", "spend");

    private final OpsSpendQueryService query;
    private final ControlPlaneAuthz authz;

    public OpsSpendController(OpsSpendQueryService query, ControlPlaneAuthz authz) {
        this.query = query;
        this.authz = authz;
    }

    @GetMapping("/spend")
    public OpsSpendPage spend(
            @RequestParam(name = "entity_type", defaultValue = "KEY") String entityType,
            @RequestParam(defaultValue = "all") String filter,
            @RequestParam(defaultValue = "util") String sort,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) UUID org,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {

        String type = entityType == null ? "KEY" : entityType.toUpperCase();
        // Whitelist EVERY structural param — an unknown value falls to the safe default, never into SQL.
        String f = FILTERS.contains(filter) ? filter : "all";
        String s = SORTS.contains(sort) ? sort : "util";
        if (!ENTITY_TYPES.contains(type)) {
            type = "KEY";
        }
        int boundedPage = Math.max(0, page);
        int boundedSize = Math.min(Math.max(1, size), AdminPaging.MAX_PAGE_SIZE);

        UUID orgScope = resolveOrgScope(org);
        // CORE-4 closing: today this seam call is EVIDENCE, not the protection - the old
        // evaluation admits any authenticated control-plane role, and the thing actually
        // keeping tenants apart is the server-injected query scope (untouched; two mechanisms
        // beat one). It becomes protection at the flip: a null resolved scope targets the
        // ROOT with an ADMIN floor (the ruled degradation), refusing grantless principals.
        authz.requireAtLeast("ops.spend",
                orgScope == null ? TargetKind.ROOT : TargetKind.ORG, orgScope,
                orgScope == null ? dev.pointsman.gateway.core.grant.Role.ADMIN
                        : dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldAnyRoleRule(Role.ADMIN, Role.TENANT_ADMIN, Role.VIEWER));
        return query.page(type, orgScope, f, s, search, boundedPage, boundedSize);
    }

    /**
     * The isolation chokepoint: an ADMIN reads cross-tenant (null = no org filter) or narrows with an
     * explicit {@code ?org=}; any other role is FORCED to its own org — the client {@code org} is never
     * consulted. Mirrors the governing principle: the operator owns the boundaries between tenants; a
     * tenant admin owns only inside their own.
     */
    private UUID resolveOrgScope(UUID clientOrg) {
        GatewayUserPrincipal actor = principal();
        if (actor == null) {
            throw new AccessDeniedException("unauthenticated");   // the chain should have caught this already
        }
        if (actor.getRole() == Role.ADMIN) {
            return clientOrg;                 // operator: cross-tenant, or an explicit narrowing
        }
        return actor.getOrgId();              // server-injected; a client-supplied org is ignored
    }

    private static GatewayUserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
    }
}
