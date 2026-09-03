package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * THE workspace-level scoping gate (P1.3) — one reusable component enforcing
 * <b>Actor(orgRole, orgId, workspaceMemberships) → Action → Workspace</b> at every
 * workspace-addressed control-plane endpoint. Mirrors the key endpoints'
 * conventions, including its status-code split:
 *
 * <ul>
 *   <li><b>404, never 403, for id-probed invisibility</b> ({@link #requireVisible}): a workspace the
 *       caller cannot see produces the SAME {@code not_found_error} as a nonexistent one, so
 *       cross-org/cross-workspace probing can never confirm a workspace id exists.</li>
 *   <li><b>403 for visible-but-forbidden</b> ({@link #requireManage}/{@link #requireUse}): the caller
 *       can see the workspace (it exists for them — no existence leak in the status) but lacks the
 *       role for the action (a MEMBER inviting, a VIEWER writing).</li>
 * </ul>
 *
 * <h2>The rules (two-level model, ruled in P1)</h2>
 * <table>
 *   <caption>action → who may</caption>
 *   <tr><th>see (visible)</th><td>ADMIN · own-org TENANT_ADMIN/VIEWER · any member of the workspace</td></tr>
 *   <tr><th>read (list keys/members)</th><td>everyone visible</td></tr>
 *   <tr><th>use (create keys)</th><td>ADMIN · own-org TENANT_ADMIN · WORKSPACE_ADMIN · MEMBER — <b>not VIEWER</b> (org read-only)</td></tr>
 *   <tr><th>manage (members, config)</th><td>ADMIN · own-org TENANT_ADMIN · WORKSPACE_ADMIN — <b>never MEMBER</b> (the leak vector), never VIEWER</td></tr>
 * </table>
 *
 * <p>Call order in a controller is load-bearing: {@code requireVisible} FIRST (the 404 probe guard),
 * then the action check (the 403) — reversing them would 403 an invisible workspace and leak that it
 * exists. Every check runs server-side against the SecurityContext; there is no UI gating to trust.
 */
@Component("workspaceScope")
public class WorkspaceScope {

    private final AppRepository apps;
    private final WorkspaceMembershipRepository memberships;
    private final dev.pointsman.gateway.core.shadow.ShadowAuthz shadow;

    public WorkspaceScope(AppRepository apps, WorkspaceMembershipRepository memberships,
                          dev.pointsman.gateway.core.shadow.ShadowAuthz shadow) {
        this.apps = apps;
        this.memberships = memberships;
        this.shadow = shadow;
    }

    /**
     * Loads the workspace, throwing the standard 404 unless it exists AND is visible to the caller —
     * a foreign workspace and a missing one produce byte-identical {@code not_found_error} responses
     * (the anti-probing contract the key endpoints follow).
     */
    public App requireVisible(UUID workspaceId) {
        App workspace = apps.findById(workspaceId)
                .orElseThrow(() -> notFound(workspaceId));
        GatewayUserPrincipal actor = principal();
        if (actor == null) {
            // Non-human authentication (should be unreachable behind the /admin chain) — never visible.
            throw notFound(workspaceId);
        }
        boolean oldAllowed = isGlobalAdmin(actor) || sameOrg(actor, workspace)
                || membership(actor, workspace).isPresent();
        if (decide("workspace.visible", actor, workspace, dev.pointsman.gateway.core.grant.Role.VIEWER, oldAllowed)) {
            return workspace;
        }
        throw notFound(workspaceId);
    }

    /**
     * 403 unless the caller may MANAGE this (already-visible) workspace: invite/remove members,
     * change roles, configure it. ADMIN, its org's TENANT_ADMIN, or its WORKSPACE_ADMIN — never
     * MEMBER (the documented leak vector: plain members never invite), never VIEWER.
     */
    public void requireManage(App workspace) {
        GatewayUserPrincipal actor = principal();
        if (actor != null) {
            boolean oldAllowed = isGlobalAdmin(actor)
                    || (actor.getRole() == Role.TENANT_ADMIN && sameOrg(actor, workspace))
                    || hasWorkspaceRole(actor, workspace, WorkspaceRole.WORKSPACE_ADMIN);
            if (decide("workspace.manage", actor, workspace, dev.pointsman.gateway.core.grant.Role.ADMIN, oldAllowed)) {
                return;
            }
        }
        throw forbidden("not allowed to manage workspace " + workspace.getId());
    }

    /**
     * 403 unless the caller may USE this (already-visible) workspace — create keys in it. Everyone
     * in the manage set, plus its MEMBERs. NOT an org VIEWER: visible-read-only means read-only.
     */
    public void requireUse(App workspace) {
        GatewayUserPrincipal actor = principal();
        if (actor != null) {
            boolean oldAllowed = isGlobalAdmin(actor)
                    || (actor.getRole() == Role.TENANT_ADMIN && sameOrg(actor, workspace))
                    || membership(actor, workspace).isPresent();
            if (decide("workspace.use", actor, workspace, dev.pointsman.gateway.core.grant.Role.DEVELOPER, oldAllowed)) {
                return;
            }
        }
        throw forbidden("not allowed to create keys in workspace " + workspace.getId());
    }

    /**
     * CORE-3b: the decision seam. The OLD rule is evaluated above and passed in; which model's
     * answer governs the request is ShadowAuthz's choice ({@code pointsman.authz.core.decides},
     * default TRUE = the core's answer governs and the old answer is the fallback on a gap the
     * core cannot answer; false = the old answer comes straight back and the new model only
     * compares, byte-identical to the CORE-2b shadow). The outer wall stands EITHER way: if the seam
     * itself throws - which its own contract already forbids - the old decision is served, so
     * a broken bridge can never break a request. The required-role argument is the mapping
     * hypothesis (visible=VIEWER, use=DEVELOPER, manage=ADMIN).
     */
    private boolean decide(String gate, GatewayUserPrincipal actor, App workspace,
                           dev.pointsman.gateway.core.grant.Role required, boolean oldAllowed) {
        try {
            return shadow.decide(gate, actor.getAccountId(),
                    dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind.WORKSPACE,
                    workspace.getId(), required, oldAllowed);
        } catch (Throwable ignored) {
            // the bridge can never break a request - even a seam that throws outright
            return oldAllowed;
        }
    }

    // ── the actor + rule primitives ─────────────────────────────────────────────

    private static GatewayUserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
    }

    private static boolean isGlobalAdmin(GatewayUserPrincipal actor) {
        return actor.getRole() == Role.ADMIN;
    }

    /** Org-scoped visibility: TENANT_ADMIN and VIEWER see every workspace of their own org. */
    private static boolean sameOrg(GatewayUserPrincipal actor, App workspace) {
        return actor.getOrgId() != null && actor.getOrgId().equals(workspace.getOrgId());
    }

    private Optional<WorkspaceMembership> membership(GatewayUserPrincipal actor, App workspace) {
        return memberships.findByAccountIdAndWorkspaceId(actor.getAccountId(), workspace.getId());
    }

    private boolean hasWorkspaceRole(GatewayUserPrincipal actor, App workspace, WorkspaceRole role) {
        return membership(actor, workspace).map(m -> m.getWorkspaceRole() == role).orElse(false);
    }

    /** Byte-identical for foreign and missing — existence is never confirmed across a scope line. */
    private static AdminException notFound(UUID workspaceId) {
        return AdminException.notFound("unknown workspace " + workspaceId);
    }

    private static AdminException forbidden(String message) {
        return new AdminException(HttpStatus.FORBIDDEN, "forbidden_error", message);
    }
}
