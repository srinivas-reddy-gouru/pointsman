package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.User;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * CORE-4 group three: the user-tier scoping gates, promoted out of
 * HierarchyUserController's private helpers so they are ON the seam and the every-method
 * rule can see them. The ruling this implements: a call counts as the seam only if it
 * routes through {@code decide} - the old helpers' app-scoped branch always did (it
 * delegates to {@link WorkspaceScope}), and their org-direct branch now does too.
 *
 * <ul>
 *   <li>{@link #requireVisible}: the 404 probe guard - an app-scoped user inherits its
 *       app's visibility; an org-direct user is visible to the operator and to ANY role of
 *       its own org (floor VIEWER at the org scope). Foreign = the same not-found as
 *       missing.</li>
 *   <li>{@link #requireCreate}: who may mint keys for the user - the app's
 *       {@code requireUse} (MEMBER+, never VIEWER), or org-direct ADMIN/own-org
 *       TENANT_ADMIN (floor ADMIN); 403.</li>
 *   <li>{@link #requireManage}: who may re-tune the user's limits - the app's
 *       {@code requireManage} (stricter: MEMBERs mint keys but never re-tune), or
 *       org-direct ADMIN/own-org TENANT_ADMIN (floor ADMIN); 403.</li>
 * </ul>
 *
 * <p>An org-direct user whose owning org is null degrades to the PLATFORM ROOT with an
 * ADMIN floor (the ruled null-org degradation): the old checks admitted only the operator
 * for such rows - equals(null) is false for every org principal - and root-with-ADMIN
 * reproduces exactly that admittance.
 */
@Component
public class UserScope {

    private final WorkspaceScope workspaceScope;
    private final ControlPlaneAuthz authz;

    public UserScope(WorkspaceScope workspaceScope, ControlPlaneAuthz authz) {
        this.workspaceScope = workspaceScope;
        this.authz = authz;
    }

    /** 404 probe guard; returns the user's app when app-scoped, null when org-direct. */
    public App requireVisible(User user) {
        if (user.getAppId() != null) {
            return workspaceScope.requireVisible(user.getAppId());
        }
        // the old org-direct evaluation, preserved as written
        GatewayUserPrincipal actor = principal();
        boolean oldAllowed = actor != null && (actor.getRole() == Role.ADMIN
                || (actor.getOrgId() != null && actor.getOrgId().equals(user.getOrgId())));
        authz.requireAtLeastOrNotFound("user.visible",
                targetKind(user), targetId(user), floorOrDegraded(user, dev.pointsman.gateway.core.grant.Role.VIEWER),
                oldAllowed, "unknown user " + user.getId());
        return null;
    }

    /** 403 unless the caller may mint keys for this (already-visible) user. */
    public void requireCreate(User user, App app) {
        if (app != null) {
            workspaceScope.requireUse(app);
            return;
        }
        authz.requireAtLeast("user.use", targetKind(user), targetId(user),
                floorOrDegraded(user, dev.pointsman.gateway.core.grant.Role.ADMIN),
                oldOrgDirectAdminRule(user));
    }

    /** 403 unless the caller may re-tune this (already-visible) user's limits. */
    public void requireManage(User user, App app) {
        if (app != null) {
            workspaceScope.requireManage(app);
            return;
        }
        authz.requireAtLeast("user.manage", targetKind(user), targetId(user),
                floorOrDegraded(user, dev.pointsman.gateway.core.grant.Role.ADMIN),
                oldOrgDirectAdminRule(user));
    }

    /** The old org-direct write evaluation, preserved as written: ADMIN, or the org's TENANT_ADMIN. */
    private boolean oldOrgDirectAdminRule(User user) {
        GatewayUserPrincipal actor = principal();
        return actor != null && (actor.getRole() == Role.ADMIN
                || (actor.getRole() == Role.TENANT_ADMIN
                    && actor.getOrgId() != null && actor.getOrgId().equals(user.getOrgId())));
    }

    private static TargetKind targetKind(User user) {
        return user.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG;
    }

    private static UUID targetId(User user) {
        return user.getOrgId();
    }

    /** The ruled null-org degradation: root target carries an ADMIN floor, whatever the row's. */
    private static dev.pointsman.gateway.core.grant.Role floorOrDegraded(User user,
                                                                  dev.pointsman.gateway.core.grant.Role floor) {
        return user.getOrgId() == null ? dev.pointsman.gateway.core.grant.Role.ADMIN : floor;
    }

    private static GatewayUserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
    }
}
