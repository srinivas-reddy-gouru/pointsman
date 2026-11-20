package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.api.admin.LimitRuleWire.CreateLimitRuleRequest;
import dev.pointsman.gateway.api.admin.LimitRuleWire.LimitRuleResponse;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.WorkspaceScope;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * THE RULES' DOOR - list, create and delete, per scope. Every capability the ladder gained
 * (per-person shares, model-qualified caps, session ceilings, warn tiers, degrade targets) was
 * expressible by writing a row and unreachable through any endpoint; this adds nothing BUT the
 * door: construction refusals, the same-shape conflict, the honesty clamp, the same-tx audit
 * and the after-commit snapshot reload are all the service's properties.
 *
 * <p><b>Authorization reuses the floors the existing limit endpoints already have</b>, check
 * for check: the org door carries the org endpoints' floors (read = own-org VIEWER, write =
 * ADMIN, exactly {@code GET /organizations/{id}} and {@code PUT /organizations/{id}/limits});
 * the app door carries the workspace floors ({@code requireVisible} 404-probe first, then
 * {@code requireManage} for writes, exactly {@code PUT /apps/{id}/limits}). Nothing invented.
 */
@RestController
@RequestMapping("/admin")
public class LimitRuleController {

    private final IdentityAdminService identityAdmin;
    private final ControlPlaneAuthz authz;
    private final WorkspaceScope workspaceScope;

    public LimitRuleController(IdentityAdminService identityAdmin, ControlPlaneAuthz authz,
                               WorkspaceScope workspaceScope) {
        this.identityAdmin = identityAdmin;
        this.authz = authz;
        this.workspaceScope = workspaceScope;
    }

    // ── the org door (the org limit endpoints' floors) ──────────────────────────────

    @GetMapping("/organizations/{orgId}/rules")
    public List<LimitRuleResponse> listOrgRules(@PathVariable UUID orgId) {
        authz.requireAtLeast("admin.org.read", TargetKind.ORG, orgId, Role.VIEWER,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER));
        return identityAdmin.listLimitRules("org", orgId).stream()
                .map(LimitRuleResponse::from).toList();
    }

    public record RulePage(List<LimitRuleResponse> items, long total, int page, int size, List<LimitRuleResponse> references) { }
    private RulePage page(String level, UUID id, int page, int size, String search) {
        var p = identityAdmin.pageLimitRules(level,id,page,size,search);
        return new RulePage(p.items().stream().map(LimitRuleResponse::from).toList(),p.total(),p.page(),p.size(),p.references().stream().map(LimitRuleResponse::from).toList());
    }
    @GetMapping("/organizations/{orgId}/rules/page")
    public RulePage orgPage(@PathVariable UUID orgId, @org.springframework.web.bind.annotation.RequestParam(defaultValue="0") int page,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue="25") int size, @org.springframework.web.bind.annotation.RequestParam(defaultValue="") String search) {
        authz.requireAtLeast("admin.org.read",TargetKind.ORG,orgId,Role.VIEWER,
                authz.oldOwnOrgRule(orgId,dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,dev.pointsman.gateway.tenancy.Role.VIEWER));
        return page("org",orgId,page,size,search);
    }
    @GetMapping("/apps/{appId}/rules/page")
    public RulePage appPage(@PathVariable UUID appId, @org.springframework.web.bind.annotation.RequestParam(defaultValue="0") int page,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue="25") int size, @org.springframework.web.bind.annotation.RequestParam(defaultValue="") String search) {
        workspaceScope.requireVisible(appId);
        return page("app",appId,page,size,search);
    }

    @PostMapping("/organizations/{orgId}/rules")
    @ResponseStatus(HttpStatus.CREATED)
    public LimitRuleResponse createOrgRule(@PathVariable UUID orgId,
                                           @RequestBody CreateLimitRuleRequest request) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var created = identityAdmin.createLimitRule("org", orgId, request.toDraft());
        return LimitRuleResponse.from(new IdentityAdminService.ScopedRule(created, null, null));
    }

    /** WHERE THE STEER GOES: the same-shape conflict names an existing rule, and this is how a
     *  client edits it. Same write floor as create; the body is the complete rule (the create
     *  shape) - shape must match, the number and the action's own fields land as sent. */
    @PutMapping("/organizations/{orgId}/rules/{ruleId}")
    public LimitRuleResponse updateOrgRule(@PathVariable UUID orgId, @PathVariable UUID ruleId,
                                           @RequestBody CreateLimitRuleRequest request) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var updated = identityAdmin.updateLimitRule("org", orgId, ruleId, request.toDraft());
        return LimitRuleResponse.from(new IdentityAdminService.ScopedRule(updated, null, null));
    }

    @DeleteMapping("/organizations/{orgId}/rules/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteOrgRule(@PathVariable UUID orgId, @PathVariable UUID ruleId) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        identityAdmin.deleteLimitRule("org", orgId, ruleId);
    }

    // ── the app door (the workspace limit endpoint's floors) ────────────────────────

    @GetMapping("/apps/{appId}/rules")
    public List<LimitRuleResponse> listAppRules(@PathVariable UUID appId) {
        workspaceScope.requireVisible(appId);              // 404 probe guard: visible = readable
        return identityAdmin.listLimitRules("app", appId).stream()
                .map(LimitRuleResponse::from).toList();
    }

    @PostMapping("/apps/{appId}/rules")
    @ResponseStatus(HttpStatus.CREATED)
    public LimitRuleResponse createAppRule(@PathVariable UUID appId,
                                           @RequestBody CreateLimitRuleRequest request) {
        App app = workspaceScope.requireVisible(appId);    // 404 probe guard FIRST
        workspaceScope.requireManage(app);                 // then 403: config is a manage action
        var created = identityAdmin.createLimitRule("app", appId, request.toDraft());
        return LimitRuleResponse.from(new IdentityAdminService.ScopedRule(created, null, null));
    }

    @PutMapping("/apps/{appId}/rules/{ruleId}")
    public LimitRuleResponse updateAppRule(@PathVariable UUID appId, @PathVariable UUID ruleId,
                                           @RequestBody CreateLimitRuleRequest request) {
        App app = workspaceScope.requireVisible(appId);    // 404 probe guard FIRST
        workspaceScope.requireManage(app);                 // then 403: config is a manage action
        var updated = identityAdmin.updateLimitRule("app", appId, ruleId, request.toDraft());
        return LimitRuleResponse.from(new IdentityAdminService.ScopedRule(updated, null, null));
    }

    @DeleteMapping("/apps/{appId}/rules/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteAppRule(@PathVariable UUID appId, @PathVariable UUID ruleId) {
        App app = workspaceScope.requireVisible(appId);    // 404 probe guard FIRST
        workspaceScope.requireManage(app);                 // then 403: config is a manage action
        identityAdmin.deleteLimitRule("app", appId, ruleId);
    }
}
