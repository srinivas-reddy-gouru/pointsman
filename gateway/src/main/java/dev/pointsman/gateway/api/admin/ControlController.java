package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.api.admin.ControlEffectiveService.EffectiveConfig;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettingsService;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettingsService.SettingWrite;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettingsService;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettingsService.TenantWrite;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code /admin/control/*}: the honest control surface.
 * <ul>
 *   <li>{@code GET /effective} (P5a) — the four domains' live effective config; read-only.</li>
 *   <li>{@code PUT /guardrails/{rule}} (P5b) — write a rule's GLOBAL DB-truth (enabled / mode /
 *       params / the operator's {@code tenant_policy}); ADMIN-only.</li>
 *   <li>{@code GET /guardrails/tenant?org=} + {@code PUT /guardrails/{rule}/tenant?org=} (P5c) —
 *       an org's RESTRICT-ONLY overrides; a TENANT_ADMIN writes ONLY their own org, and cannot
 *       set the operator's per-rule policy. The clamp (not the write) is the security boundary.</li>
 * </ul>
 */
@RestController
@RequestMapping("/admin/control")
public class ControlController {

    private final ControlEffectiveService effective;
    private final GuardrailSettingsService guardrails;
    private final GuardrailTenantSettingsService tenantGuardrails;
    private final dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings tenantSnapshot;
    private final dev.pointsman.gateway.tenancy.WorkspaceScope workspaceScope;
    private final ControlPlaneAuthz authz;

    public ControlController(ControlEffectiveService effective, GuardrailSettingsService guardrails,
                             GuardrailTenantSettingsService tenantGuardrails,
                             dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings tenantSnapshot,
                             dev.pointsman.gateway.tenancy.WorkspaceScope workspaceScope, ControlPlaneAuthz authz) {
        this.effective = effective;
        this.guardrails = guardrails;
        this.tenantGuardrails = tenantGuardrails;
        this.tenantSnapshot = tenantSnapshot;
        this.workspaceScope = workspaceScope;
        this.authz = authz;
    }

    @GetMapping("/effective")
    public EffectiveConfig effective() {
        authz.requireAtLeast("control.global", TargetKind.ROOT, null,
                dev.pointsman.gateway.core.grant.Role.ADMIN, authz.oldOperatorRule());
        return effective.collect();
    }

    // ── the GLOBAL guardrail write (ADMIN — includes the operator's tenant_policy lever) ──

    /** A PATCH (docs/reference/admin-api.md): every field is optional, and an absent one keeps the rule's current value
     *  (v1 qualification gate 6 - {@code enabled} was a primitive, so a mode-only patch switched the rule off). */
    public record GuardrailSettingRequest(Boolean enabled, String mode, Map<String, Object> params,
                                          String tenant_policy) { }

    @PutMapping("/guardrails/{ruleKey}")
    public ResponseEntity<Void> updateGuardrail(@PathVariable("ruleKey") String ruleKey,
                                                @RequestBody GuardrailSettingRequest req) {
        authz.requireAtLeast("control.global", TargetKind.ROOT, null,
                dev.pointsman.gateway.core.grant.Role.ADMIN, authz.oldOperatorRule());
        guardrails.update(ruleKey, new SettingWrite(req.enabled(), req.mode(), req.params(), req.tenant_policy()));
        return ResponseEntity.noContent().build();
    }

    // ── the TENANT guardrail surface (TENANT_ADMIN own-org, or ADMIN) ──

    /** NO {@code tenant_policy} field — the operator's lever is ADMIN-only, structurally absent here. */
    public record TenantGuardrailRequest(boolean enabled, String mode, Map<String, Object> params) { }

    @GetMapping("/guardrails/tenant")
    public List<ControlEffectiveService.TenantRuleView> tenantView(@RequestParam("org") UUID org) {
        authz.requireAtLeast("control.tenant-guardrails", TargetKind.ORG, org,
                dev.pointsman.gateway.core.grant.Role.ADMIN,
                authz.oldOwnOrgRule(org, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        return effective.tenantGuardrails(org.toString());
    }

    @PutMapping("/guardrails/{ruleKey}/tenant")
    public ResponseEntity<Void> updateTenantGuardrail(@PathVariable("ruleKey") String ruleKey,
                                                      @RequestParam("org") UUID org,
                                                      @RequestBody TenantGuardrailRequest req) {
        authz.requireAtLeast("control.tenant-guardrails", TargetKind.ORG, org,
                dev.pointsman.gateway.core.grant.Role.ADMIN,
                authz.oldOwnOrgRule(org, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        tenantGuardrails.update(org, ruleKey, new TenantWrite(req.enabled(), req.mode(), req.params()));
        return ResponseEntity.noContent().build();
    }

    // ── the WORKSPACE (group) guardrail surface — the team lead's own row ──

    /** One workspace-held row, echoed as written. Absent rules hold no row (they inherit). */
    public record WorkspaceRuleView(String rule, boolean enabled, String mode, Map<String, Object> params) { }

    /**
     * The rows THIS workspace holds — the honest echo of what its admin wrote, not the effective
     * projection (that composes global → tenant → group and lives on the effective surface).
     * Authorization mirrors the write: the anti-probe 404 first, then manage — reading a team's
     * guardrail config is configuring-adjacent, and the tenant equivalent is likewise gated at
     * its admin.
     */
    @GetMapping("/guardrails/workspace")
    public List<WorkspaceRuleView> workspaceView(@RequestParam("workspace") UUID workspaceId) {
        dev.pointsman.gateway.identity.App workspace = workspaceScope.requireVisible(workspaceId);
        workspaceScope.requireManage(workspace);
        return tenantSnapshot.allForScope(dev.pointsman.gateway.core.store.Derivation.appScopeId(workspace.getId()))
                .entrySet().stream()
                .map(e -> new WorkspaceRuleView(e.getKey(), e.getValue().enabled(),
                        e.getValue().mode().name().toLowerCase(java.util.Locale.ROOT), e.getValue().params()))
                .sorted(java.util.Comparator.comparing(WorkspaceRuleView::rule))
                .toList();
    }

    /**
     * The workspace's THREE-LEVEL projection: global floor, org row, group row, the effective,
     * and WHICH LEVEL BINDS per facet - from the server's resolver, never a client refold
     * (four declared operators re-implemented on a screen would drift the first time one
     * changed). Same floor as {@link #workspaceView}: anti-probe 404, then manage.
     */
    @GetMapping("/guardrails/workspace-effective")
    public List<ControlEffectiveService.GroupRuleView> workspaceEffective(
            @RequestParam("workspace") UUID workspaceId) {
        dev.pointsman.gateway.identity.App workspace = workspaceScope.requireVisible(workspaceId);
        workspaceScope.requireManage(workspace);
        return effective.workspaceGuardrails(workspace.getOrgId(), workspace.getId());
    }

    /**
     * Write one workspace's GROUP row. WHO: the {@code WorkspaceScope} manage set — ADMIN, the
     * org's own TENANT_ADMIN, or the workspace's WORKSPACE_ADMIN; never MEMBER, never VIEWER —
     * the same seam every workspace-addressed endpoint uses, with the anti-probe 404 first (a
     * sibling's workspace id must not be confirmable). The floor matches the tenant equivalent:
     * the admin OF the targeted boundary. Like the tenant write, this is not the security
     * boundary — the resolve-time clamp is, and a group row can only tighten (relax is
     * TENANT-only in the resolver).
     */
    @PutMapping("/guardrails/{ruleKey}/workspace")
    public ResponseEntity<Void> updateWorkspaceGuardrail(@PathVariable("ruleKey") String ruleKey,
                                                         @RequestParam("workspace") UUID workspaceId,
                                                         @RequestBody TenantGuardrailRequest req) {
        dev.pointsman.gateway.identity.App workspace = workspaceScope.requireVisible(workspaceId);
        workspaceScope.requireManage(workspace);
        tenantGuardrails.updateGroup(workspace.getOrgId(), workspace.getId(), ruleKey,
                new TenantWrite(req.enabled(), req.mode(), req.params()));
        return ResponseEntity.noContent().build();
    }
}
