package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.User;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.tenancy.AdminException;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.UserScope;
import dev.pointsman.gateway.tenancy.WorkspaceScope;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Slice 1b — the Users tier of the hierarchy drill (organizations → apps → <b>users</b> → api_keys).
 * A user here is a limit-bearing hierarchy identity ({@link User}), NOT an {@code admin_accounts}
 * console login — so this lives apart from {@link AdminController}'s {@code /admin/users} account CRUD.
 *
 * <p>Isolation, same as 1a (M-CROSS-ORG-ISOLATION on every endpoint):
 * <ul>
 *   <li>app-scoped ({@code /apps/{appId}/users}) → {@link WorkspaceScope#requireVisible} (404-as-missing);</li>
 *   <li>org-scoped ({@code /organizations/{orgId}/users}) → the {@code principal.orgId == #orgId} SpEL;</li>
 *   <li>the user's-keys leaf ({@code /users/{userId}/keys}) → resolve the user, then inherit its app's
 *       visibility (a foreign user's app is 404) — org-direct users fall back to an org match.</li>
 * </ul>
 */
@RestController
@RequestMapping("/admin")
public class HierarchyUserController {

    private static final Map<String, String> USER_SORT = Map.of("email", "email", "created_at", "createdAt");
    private static final Map<String, String> KEY_SORT = Map.of("created_at", "createdAt");

    private final IdentityAdminService identityAdmin;
    private final WorkspaceScope workspaceScope;

    private final dev.pointsman.gateway.identity.LimitClamp limitClamp;
    private final dev.pointsman.gateway.identity.LimitRuleReads limitReads;
    private final dev.pointsman.gateway.tenancy.BudgetRollupReader rollupReader;
    private final ControlPlaneAuthz authz;
    private final UserScope userScope;
    private final dev.pointsman.gateway.tenancy.AdminAccountService accounts;


    public HierarchyUserController(IdentityAdminService identityAdmin, WorkspaceScope workspaceScope,
                                   dev.pointsman.gateway.identity.LimitClamp limitClamp,
                                   dev.pointsman.gateway.tenancy.BudgetRollupReader rollupReader,
                                   ControlPlaneAuthz authz, UserScope userScope,
                                   dev.pointsman.gateway.identity.LimitRuleReads limitReads,
            dev.pointsman.gateway.tenancy.AdminAccountService accounts) {
        this.accounts = accounts;
        this.userScope = userScope;
        this.identityAdmin = identityAdmin;
        this.workspaceScope = workspaceScope;
        this.limitClamp = limitClamp;
        this.limitReads = limitReads;
        this.rollupReader = rollupReader;
        this.authz = authz;
    }

    // ── Users under an app (id-probed → 404-as-missing FIRST) ────────────────────

    @GetMapping("/apps/{appId}/users")
    public PageResponse<HierarchyUserResponse> listAppUsers(
            @PathVariable UUID appId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {
        App app = workspaceScope.requireVisible(appId);             // 404 probe guard
        Pageable pageable = AdminPaging.of(page, size, sort, USER_SORT, Sort.by(Sort.Direction.DESC, "createdAt"));
        // Slice 2b: every user on this page shares the app ceiling (app → org → global) — resolved ONCE (O(page)).
        var ceiling = limitClamp.ceilingFor(null, app.getId(), app.getOrgId());
        return usersPage(identityAdmin.pageUsersByApp(appId, search, pageable), ceiling);
    }

    @PostMapping("/apps/{appId}/users")
    @ResponseStatus(HttpStatus.CREATED)
    public HierarchyUserResponse createUser(@PathVariable UUID appId,
                                            @Valid @RequestBody CreateHierarchyUserRequest request) {
        App app = workspaceScope.requireVisible(appId);             // 404 probe guard FIRST
        workspaceScope.requireManage(app);                         // then 403: VIEWER/MEMBER never create
        var createdUser = identityAdmin.createUser(app.getOrgId(), appId, request.email(),
                IdentityAdminService.LimitSpec.NONE);
        return HierarchyUserResponse.from(createdUser, limitReads.of("user", createdUser.getId()));
    }

    // ── Users under an org (path-scoped → 403 on mismatch) ───────────────────────

    @GetMapping("/organizations/{orgId}/users")
    public PageResponse<HierarchyUserResponse> listOrgUsers(
            @PathVariable UUID orgId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {
        authz.requireAtLeast("hierarchy.users", TargetKind.ORG, orgId,
                dev.pointsman.gateway.core.grant.Role.VIEWER,
                authz.oldOwnOrgRule(orgId, Role.TENANT_ADMIN, Role.VIEWER));
        Pageable pageable = AdminPaging.of(page, size, sort, USER_SORT, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<User> result = identityAdmin.pageUsersByOrg(orgId, search, pageable);
        List<User> content = result.getContent();
        List<UUID> ids = content.stream().map(User::getId).toList();
        // Slice 3c: the org-users list spans many apps, so there's no single shared parent — resolve effective
        // PER USER via batched distinct parents (O(page): 2 queries for the distinct apps + the org, folded in
        // memory), so this list's limit column is populated like the other four. Zero per-row queries.
        var ceilings = limitClamp.ceilingsForOrgUsers(content, orgId);
        Map<UUID, Long> keyCounts = identityAdmin.keyCountsByUser(ids);
        var pr = rollupReader.pageRollup("USER", ids, java.time.Instant.now());
        var ownMap = limitReads.ofAll("user", ids);   // ONE query for the page
        return PageResponse.of(result, u -> {
                var own = ownMap.getOrDefault(u.getId(), dev.pointsman.gateway.identity.LimitRuleReads.LimitValues.NONE);
                return HierarchyUserResponse.from(u, own, keyCounts.getOrDefault(u.getId(), 0L),
                        limitClamp.effectiveWith(ceilings.get(u.getId()),
                                own.rpm(), own.tpm(), own.budget(), u.getConcurrencyLimit()),
                        pr.of(u.getId()));
                },
                pr.asOf(), pr.staleWindow());
    }

    // ── One user (breadcrumb lookup) — same visibility inheritance as the keys leaf ──

    @GetMapping("/users/{userId}")
    public HierarchyUserResponse getUser(@PathVariable UUID userId) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        userScope.requireVisible(user);                                  // 404 if the user's scope is foreign
        return HierarchyUserResponse.from(user, limitReads.of("user", user.getId()));
    }

    // ── A user's keys — the drill leaf (attributed keys). Scope inherits the user's app/org ──

    @GetMapping("/users/{userId}/keys")
    public PageResponse<KeyResponse> listUserKeys(
            @PathVariable UUID userId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        userScope.requireVisible(user);                                  // 404 if the user's scope is foreign
        Pageable pageable = AdminPaging.of(page, size, sort, KEY_SORT, Sort.by(Sort.Direction.DESC, "createdAt"));
        // Slice 2b: every attributed key shares this user's ceiling (user → app → org → global) — resolved ONCE.
        var ceiling = limitClamp.ceilingFor(user.getId(), user.getAppId(), user.getOrgId());
        var result = identityAdmin.pageKeysByUser(userId, search, pageable);
        // Slice 3c: batched KEY rollup for this page (O(page)).
        var pr = rollupReader.pageRollup("KEY",
                result.getContent().stream().map(ApiKey::getId).toList(), java.time.Instant.now());
        var keyOwn = limitReads.ofAll("key",
                result.getContent().stream().map(ApiKey::getId).toList());
        var owners = accounts.usernamesOf(
                result.getContent().stream().map(ApiKey::getOwnerAccountId).toList());
        return PageResponse.of(result, k -> {
                var own = keyOwn.getOrDefault(k.getId(), dev.pointsman.gateway.identity.LimitRuleReads.LimitValues.NONE);
                return KeyResponse.from(k, own, limitClamp.effectiveWith(ceiling,
                        own.rpm(), own.tpm(), own.budget(), k.getConcurrencyLimit()),
                        pr.of(k.getId()), owners.get(k.getOwnerAccountId()));
                },
                pr.asOf(), pr.staleWindow());
    }

    @PostMapping("/users/{userId}/keys")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedKeyResponse issueUserKey(@PathVariable UUID userId,
                                          @RequestBody(required = false) IssueKeyRequest request) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        App app = userScope.requireVisible(user);                        // 404 if foreign
        userScope.requireCreate(user, app);                               // 403: VIEWER never creates
        IssueKeyRequest body = request == null ? IssueKeyRequest.empty() : request;
        IdentityAdminService.IssuedKey issued = identityAdmin.issueKey(body.toSpecForUser(userId, Sessions.accountId()));
        return IssuedKeyResponse.from(issued.key(), limitReads.of("key", issued.key().getId()), issued.rawKey());
    }

    // ── A user's limits (Slice 2a): visible (404-probe) → manage (403); the clamp is in the service ──

    @PutMapping("/users/{userId}/limits")
    public HierarchyUserResponse updateUserLimits(@PathVariable UUID userId, @RequestBody LimitsRequest request) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        App app = userScope.requireVisible(user);                        // 404 if foreign
        userScope.requireManage(user, app);                               // 403: VIEWER/MEMBER never manage config
        return HierarchyUserResponse.from(identityAdmin.updateUserLimits(userId, request.toSpec()),
                limitReads.of("user", userId));
    }

    /** The user's set + effective limits (resolved through its app? → org → global chain). Visible = readable. */
    @GetMapping("/users/{userId}/effective-limits")
    public dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveUserLimits(@PathVariable UUID userId) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        userScope.requireVisible(user);                                  // 404 if foreign
        return identityAdmin.effectiveUserLimits(userId);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    private PageResponse<HierarchyUserResponse> usersPage(Page<User> result,
                                                          dev.pointsman.gateway.identity.LimitClamp.Ceilings ceiling) {
        List<UUID> ids = result.getContent().stream().map(User::getId).toList();
        Map<UUID, Long> keyCounts = identityAdmin.keyCountsByUser(ids);
        // Slice 3c: batched USER rollup for this page (O(page)), same window anchor as the ops view.
        var pr = rollupReader.pageRollup("USER", ids, java.time.Instant.now());
        var ownMap = limitReads.ofAll("user", ids);   // ONE query for the page
        return PageResponse.of(result, u -> {
                var own = ownMap.getOrDefault(u.getId(), dev.pointsman.gateway.identity.LimitRuleReads.LimitValues.NONE);
                return HierarchyUserResponse.from(u, own, keyCounts.getOrDefault(u.getId(), 0L),
                        ceiling == null ? null : limitClamp.effectiveWith(ceiling,
                                own.rpm(), own.tpm(), own.budget(), u.getConcurrencyLimit()),
                        pr.of(u.getId()));
                },
                pr.asOf(), pr.staleWindow());
    }

    /** The user's-keys leaf visibility: an app-scoped user inherits its app's 404-probe; an
     *  org-direct user (app_id null) inherits an org match. Returns the app (null when org-direct). */
}
