package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.WorkspaceMembership;
import dev.pointsman.gateway.tenancy.WorkspaceMembershipService;
import dev.pointsman.gateway.tenancy.WorkspaceRole;
import dev.pointsman.gateway.tenancy.WorkspaceScope;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Workspace (app) + workspace-membership REST — the two-level scoping surface. Mirrors
 * {@link AdminController}'s conventions and applies the two rulings end-to-end:
 *
 * <ul>
 *   <li><b>Org-path endpoints</b> ({@code /admin/organizations/{orgId}/apps}) use the same
 *       {@code @PreAuthorize} SpEL org-comparison as the keys endpoints — path-scoped mismatch
 *       is a <b>403</b>.</li>
 *   <li><b>Id-probed endpoints</b> ({@code /admin/apps/{appId}/…}) call
 *       {@link WorkspaceScope#requireVisible} FIRST — a foreign workspace 404s identically to a
 *       missing one (anti-probing), then the action check ({@code requireManage}/{@code requireUse})
 *       403s the visible-but-forbidden (a MEMBER inviting, a VIEWER writing).</li>
 * </ul>
 */
@RestController
@RequestMapping("/admin")
public class WorkspaceAdminController {

    private final IdentityAdminService identityAdmin;
    private final WorkspaceScope workspaceScope;
    private final WorkspaceMembershipService members;
    private final ApiKeyRepository apiKeys;
    private final dev.pointsman.gateway.identity.LimitClamp limitClamp;
    private final dev.pointsman.gateway.identity.LimitRuleReads limitReads;
    private final dev.pointsman.gateway.tenancy.BudgetRollupReader rollupReader;
    private final ControlPlaneAuthz authz;
    private final dev.pointsman.gateway.tenancy.AdminAccountService accounts;


    public WorkspaceAdminController(IdentityAdminService identityAdmin, WorkspaceScope workspaceScope,
                                    WorkspaceMembershipService members, ApiKeyRepository apiKeys,
                                    dev.pointsman.gateway.identity.LimitClamp limitClamp,
                                    dev.pointsman.gateway.identity.LimitRuleReads limitReads,
                                    dev.pointsman.gateway.tenancy.BudgetRollupReader rollupReader,
                                    ControlPlaneAuthz authz,
            dev.pointsman.gateway.tenancy.AdminAccountService accounts) {
        this.accounts = accounts;
        this.authz = authz;
        this.identityAdmin = identityAdmin;
        this.workspaceScope = workspaceScope;
        this.members = members;
        this.apiKeys = apiKeys;
        this.limitClamp = limitClamp;
        this.limitReads = limitReads;
        this.rollupReader = rollupReader;
    }

    // ── Workspaces under an org (path-scoped → 403 on mismatch) ─────────────────

    public record CreateAppRequest(@NotBlank String name,
                                   @JsonProperty("max_budget") BigDecimal maxBudget) { }

    @PostMapping("/organizations/{orgId}/apps")
    @ResponseStatus(HttpStatus.CREATED)
    public AppResponse createApp(@PathVariable UUID orgId, @Valid @RequestBody CreateAppRequest request) {
        authz.requireAtLeast("workspace.apps", TargetKind.ORG, orgId,
                dev.pointsman.gateway.core.grant.Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        var createdApp = identityAdmin.createApp(orgId, request.name(),
                new IdentityAdminService.LimitSpec(null, null, request.maxBudget(), null, null));
        return AppResponse.from(createdApp, limitReads.of("app", createdApp.getId()));
    }

    /** Slice 1a — an org's apps: paginated, name-searched, sorted (name / created_at), with the
     *  batched per-page keys count. Same org-scope gate as the keys list (403 on cross-org). */
    private static final Map<String, String> APP_SORT = Map.of("name", "name", "created_at", "createdAt");

    @GetMapping("/organizations/{orgId}/apps")
    public PageResponse<AppResponse> listApps(
            @PathVariable UUID orgId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {
        authz.requireAtLeast("workspace.apps", TargetKind.ORG, orgId,
                dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER));
        Pageable pageable = AdminPaging.of(page, size, sort, APP_SORT,
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<App> result = identityAdmin.pageApps(orgId, search, pageable);
        List<UUID> appIds = result.getContent().stream().map(App::getId).toList();
        Map<UUID, Long> keyCounts = identityAdmin.keyCountsByApp(appIds);
        Map<UUID, Long> userCounts = identityAdmin.userCountsByApp(appIds);   // Slice 1b: live Users column
        // Slice 2b: every app on this page shares the org ceiling — resolved ONCE (O(page)).
        var ceiling = limitClamp.ceilingFor(null, null, orgId);
        // Slice 3c: batched rollup spend for the page (O(page)), same window anchor as the ops view.
        var pr = rollupReader.pageRollup("APP", appIds, java.time.Instant.now());
        var ownMap = limitReads.ofAll("app", appIds);   // ONE query for the page
        return PageResponse.of(result, a -> {
                var own = ownMap.getOrDefault(a.getId(), dev.pointsman.gateway.identity.LimitRuleReads.LimitValues.NONE);
                return AppResponse.from(a, own,
                        keyCounts.getOrDefault(a.getId(), 0L), userCounts.getOrDefault(a.getId(), 0L),
                        limitClamp.effectiveWith(ceiling, own.rpm(), own.tpm(), own.budget(),
                                a.getConcurrencyLimit()),
                        pr.of(a.getId()));
                },
                pr.asOf(), pr.staleWindow());
    }

    // ── Id-probed workspace endpoints (requireVisible → 404-as-missing FIRST) ───

    @GetMapping("/apps/{appId}")
    public AppResponse getApp(@PathVariable UUID appId) {
        return AppResponse.from(workspaceScope.requireVisible(appId), limitReads.of("app", appId));
    }

    // ── Memberships ──────────────────────────────────────────────────────────────

    public record AddMemberRequest(@NotNull @JsonProperty("account_id") UUID accountId,
                                   @NotNull @JsonProperty("workspace_role") WorkspaceRole workspaceRole) { }

    public record MembershipResponse(UUID id,
                                     @JsonProperty("account_id") UUID accountId,
                                     @JsonProperty("workspace_id") UUID workspaceId,
                                     @JsonProperty("workspace_role") WorkspaceRole workspaceRole,
                                     @JsonProperty("created_at") Instant createdAt) {
        static MembershipResponse from(WorkspaceMembership m) {
            return new MembershipResponse(m.getId(), m.getAccountId(), m.getWorkspaceId(),
                    m.getWorkspaceRole(), m.getCreatedAt());
        }
    }

    /** Everyone who can SEE the workspace can see who's in it (Linear-style member visibility). */
    @GetMapping("/apps/{appId}/members")
    public List<MembershipResponse> listMembers(@PathVariable UUID appId) {
        App workspace = workspaceScope.requireVisible(appId);          // 404 probe guard
        return members.list(workspace.getId()).stream().map(MembershipResponse::from).toList();
    }

    @GetMapping("/apps/{appId}/members/page")
    public PageResponse<MembershipResponse> memberPage(@PathVariable UUID appId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            @RequestParam(defaultValue = "") String search) {
        App workspace = workspaceScope.requireVisible(appId);
        return PageResponse.of(members.page(workspace.getId(), page, size, search), MembershipResponse::from);
    }

    @PostMapping("/apps/{appId}/members")
    @ResponseStatus(HttpStatus.CREATED)
    public MembershipResponse addMember(@PathVariable UUID appId,
                                        @Valid @RequestBody AddMemberRequest request) {
        App workspace = workspaceScope.requireVisible(appId);          // 404 probe guard FIRST
        workspaceScope.requireManage(workspace);                       // then 403: MEMBER never invites
        return MembershipResponse.from(
                members.add(workspace, request.accountId(), request.workspaceRole()));
    }

    @DeleteMapping("/apps/{appId}/members/{accountId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeMember(@PathVariable UUID appId, @PathVariable UUID accountId) {
        App workspace = workspaceScope.requireVisible(appId);          // 404 probe guard FIRST
        workspaceScope.requireManage(workspace);                       // then 403: MEMBER never removes
        members.remove(workspace, accountId);
    }

    // ── Workspace-scoped keys (MEMBER's "use" power) ─────────────────────────────

    @PostMapping("/apps/{appId}/keys")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedKeyResponse issueKey(@PathVariable UUID appId,
                                      @RequestBody(required = false) IssueKeyRequest request) {
        App workspace = workspaceScope.requireVisible(appId);          // 404 probe guard FIRST
        workspaceScope.requireUse(workspace);                          // then 403: VIEWER is read-only
        IssueKeyRequest body = request == null ? IssueKeyRequest.empty() : request;
        IdentityAdminService.IssuedKey issued =
                identityAdmin.issueKey(body.toSpec(workspace.getOrgId(), workspace.getId(), Sessions.accountId()));
        return IssuedKeyResponse.from(issued.key(), limitReads.of("key", issued.key().getId()), issued.rawKey());
    }

    // ── An app's limits (Slice 2a): id-probed (404), then manage (403 for VIEWER/MEMBER); clamp is in the service ──

    @PutMapping("/apps/{appId}/limits")
    public AppResponse updateAppLimits(@PathVariable UUID appId, @RequestBody LimitsRequest request) {
        App app = workspaceScope.requireVisible(appId);   // 404 probe guard FIRST
        workspaceScope.requireManage(app);                // then 403: config is a manage action
        return AppResponse.from(identityAdmin.updateAppLimits(appId, request.toSpec()),
                limitReads.of("app", appId));
    }

    /** The app's set + effective limits (resolved through its org → global chain). Visible = readable. */
    @GetMapping("/apps/{appId}/effective-limits")
    public dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveAppLimits(@PathVariable UUID appId) {
        workspaceScope.requireVisible(appId);             // 404 probe guard
        return identityAdmin.effectiveAppLimits(appId);
    }

    /** An app's STANDALONE keys: id-probed (404-as-missing), then paginated + searched. Slice 1b —
     *  attributed keys live under their user (one home), so this leaf shows only user-less keys. */
    private static final Map<String, String> KEY_SORT = Map.of("created_at", "createdAt");

    @GetMapping("/apps/{appId}/keys")
    public PageResponse<KeyResponse> listStandaloneKeys(
            @PathVariable UUID appId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {
        App workspace = workspaceScope.requireVisible(appId);          // 404 probe guard FIRST
        Pageable pageable = AdminPaging.of(page, size, sort, KEY_SORT,
                Sort.by(Sort.Direction.DESC, "createdAt"));
        // Slice 2b: every standalone key shares this app's ceiling (app → org → global) — resolved ONCE.
        var ceiling = limitClamp.ceilingFor(null, workspace.getId(), workspace.getOrgId());
        var result = identityAdmin.pageStandaloneKeysByApp(workspace.getId(), search, pageable);
        // Slice 3c: batched rollup spend for the page (O(page)).
        var pr = rollupReader.pageRollup("KEY",
                result.getContent().stream().map(dev.pointsman.gateway.identity.ApiKey::getId).toList(),
                java.time.Instant.now());
        var keyOwn = limitReads.ofAll("key",
                result.getContent().stream().map(dev.pointsman.gateway.identity.ApiKey::getId).toList());
        var owners = accounts.usernamesOf(
                result.getContent().stream().map(dev.pointsman.gateway.identity.ApiKey::getOwnerAccountId).toList());
        return PageResponse.of(result, k -> {
                var own = keyOwn.getOrDefault(k.getId(), dev.pointsman.gateway.identity.LimitRuleReads.LimitValues.NONE);
                return KeyResponse.from(k, own, limitClamp.effectiveWith(ceiling,
                        own.rpm(), own.tpm(), own.budget(), k.getConcurrencyLimit()),
                        pr.of(k.getId()), owners.get(k.getOwnerAccountId()));
                },
                pr.asOf(), pr.staleWindow());
    }
}
