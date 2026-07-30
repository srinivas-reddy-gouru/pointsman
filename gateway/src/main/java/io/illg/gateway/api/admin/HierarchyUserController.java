package io.illg.gateway.api.admin;

import io.illg.gateway.identity.ApiKey;
import io.illg.gateway.identity.App;
import io.illg.gateway.identity.IdentityAdminService;
import io.illg.gateway.identity.User;
import io.illg.gateway.core.shadow.ShadowAuthz.TargetKind;
import io.illg.gateway.tenancy.AdminException;
import io.illg.gateway.tenancy.ControlPlaneAuthz;
import io.illg.gateway.tenancy.GatewayUserPrincipal;
import io.illg.gateway.tenancy.Role;
import io.illg.gateway.tenancy.WorkspaceScope;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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

    private final io.illg.gateway.identity.LimitClamp limitClamp;
    private final io.illg.gateway.tenancy.BudgetRollupReader rollupReader;
    private final ControlPlaneAuthz authz;

    public HierarchyUserController(IdentityAdminService identityAdmin, WorkspaceScope workspaceScope,
                                   io.illg.gateway.identity.LimitClamp limitClamp,
                                   io.illg.gateway.tenancy.BudgetRollupReader rollupReader,
                                   ControlPlaneAuthz authz) {
        this.identityAdmin = identityAdmin;
        this.workspaceScope = workspaceScope;
        this.limitClamp = limitClamp;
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
        return HierarchyUserResponse.from(
                identityAdmin.createUser(app.getOrgId(), appId, request.email(), IdentityAdminService.LimitSpec.NONE));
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
                io.illg.gateway.core.grant.Role.VIEWER,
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
        return PageResponse.of(result, u -> HierarchyUserResponse.from(u, keyCounts.getOrDefault(u.getId(), 0L),
                limitClamp.effectiveWith(ceilings.get(u.getId()),
                        u.getRpmLimit(), u.getTpmLimit(), u.getMaxBudget(), u.getConcurrencyLimit()),
                pr.of(u.getId())),
                pr.asOf(), pr.staleWindow());
    }

    // ── One user (breadcrumb lookup) — same visibility inheritance as the keys leaf ──

    @GetMapping("/users/{userId}")
    public HierarchyUserResponse getUser(@PathVariable UUID userId) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        requireUserVisible(user);                                  // 404 if the user's scope is foreign
        return HierarchyUserResponse.from(user);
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
        requireUserVisible(user);                                  // 404 if the user's scope is foreign
        Pageable pageable = AdminPaging.of(page, size, sort, KEY_SORT, Sort.by(Sort.Direction.DESC, "createdAt"));
        // Slice 2b: every attributed key shares this user's ceiling (user → app → org → global) — resolved ONCE.
        var ceiling = limitClamp.ceilingFor(user.getId(), user.getAppId(), user.getOrgId());
        var result = identityAdmin.pageKeysByUser(userId, search, pageable);
        // Slice 3c: batched KEY rollup for this page (O(page)).
        var pr = rollupReader.pageRollup("KEY",
                result.getContent().stream().map(ApiKey::getId).toList(), java.time.Instant.now());
        return PageResponse.of(result, k -> KeyResponse.from(k, limitClamp.effectiveWith(ceiling,
                        k.getRpmLimit(), k.getTpmLimit(), k.getMaxBudget(), k.getConcurrencyLimit()),
                        pr.of(k.getId())),
                pr.asOf(), pr.staleWindow());
    }

    @PostMapping("/users/{userId}/keys")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedKeyResponse issueUserKey(@PathVariable UUID userId,
                                          @RequestBody(required = false) IssueKeyRequest request) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        App app = requireUserVisible(user);                        // 404 if foreign
        requireCanCreate(user, app);                               // 403: VIEWER never creates
        IssueKeyRequest body = request == null ? IssueKeyRequest.empty() : request;
        IdentityAdminService.IssuedKey issued = identityAdmin.issueKey(body.toSpecForUser(userId));
        return IssuedKeyResponse.from(issued.key(), issued.rawKey());
    }

    // ── A user's limits (Slice 2a): visible (404-probe) → manage (403); the clamp is in the service ──

    @PutMapping("/users/{userId}/limits")
    public HierarchyUserResponse updateUserLimits(@PathVariable UUID userId, @RequestBody LimitsRequest request) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        App app = requireUserVisible(user);                        // 404 if foreign
        requireCanManage(user, app);                               // 403: VIEWER/MEMBER never manage config
        return HierarchyUserResponse.from(identityAdmin.updateUserLimits(userId, request.toSpec()));
    }

    /** The user's set + effective limits (resolved through its app? → org → global chain). Visible = readable. */
    @GetMapping("/users/{userId}/effective-limits")
    public io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveUserLimits(@PathVariable UUID userId) {
        User user = identityAdmin.getUser(userId);                 // 404 if unknown
        requireUserVisible(user);                                  // 404 if foreign
        return identityAdmin.effectiveUserLimits(userId);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    private PageResponse<HierarchyUserResponse> usersPage(Page<User> result,
                                                          io.illg.gateway.identity.LimitClamp.Ceilings ceiling) {
        List<UUID> ids = result.getContent().stream().map(User::getId).toList();
        Map<UUID, Long> keyCounts = identityAdmin.keyCountsByUser(ids);
        // Slice 3c: batched USER rollup for this page (O(page)), same window anchor as the ops view.
        var pr = rollupReader.pageRollup("USER", ids, java.time.Instant.now());
        return PageResponse.of(result, u -> HierarchyUserResponse.from(u, keyCounts.getOrDefault(u.getId(), 0L),
                ceiling == null ? null : limitClamp.effectiveWith(ceiling,
                        u.getRpmLimit(), u.getTpmLimit(), u.getMaxBudget(), u.getConcurrencyLimit()),
                pr.of(u.getId())),
                pr.asOf(), pr.staleWindow());
    }

    /** The user's-keys leaf visibility: an app-scoped user inherits its app's 404-probe; an
     *  org-direct user (app_id null) inherits an org match. Returns the app (null when org-direct). */
    private App requireUserVisible(User user) {
        if (user.getAppId() != null) {
            return workspaceScope.requireVisible(user.getAppId());  // foreign app → 404-as-missing
        }
        GatewayUserPrincipal actor = principal();
        if (actor != null && (actor.getRole() == Role.ADMIN
                || (actor.getOrgId() != null && actor.getOrgId().equals(user.getOrgId())))) {
            return null;
        }
        throw AdminException.notFound("unknown user " + user.getId());   // anti-probe: same as missing
    }

    /** Who may create a key for a user: an app-scoped user uses the app's {@code requireUse} (MEMBER+,
     *  never VIEWER); an org-direct user needs ADMIN or its org's TENANT_ADMIN. */
    private void requireCanCreate(User user, App app) {
        if (app != null) {
            workspaceScope.requireUse(app);
            return;
        }
        GatewayUserPrincipal actor = principal();
        if (actor != null && (actor.getRole() == Role.ADMIN
                || (actor.getRole() == Role.TENANT_ADMIN
                    && actor.getOrgId() != null && actor.getOrgId().equals(user.getOrgId())))) {
            return;
        }
        throw new AccessDeniedException("not allowed to create keys for user " + user.getId());
    }

    /** Who may change a user's limits (a manage/config action): an app-scoped user uses the app's
     *  {@code requireManage} (WORKSPACE_ADMIN+/TENANT_ADMIN, never MEMBER/VIEWER); an org-direct user
     *  needs ADMIN or its org's TENANT_ADMIN. Stricter than {@code requireCanCreate} — MEMBERs mint keys
     *  but never re-tune limits. */
    private void requireCanManage(User user, App app) {
        if (app != null) {
            workspaceScope.requireManage(app);
            return;
        }
        GatewayUserPrincipal actor = principal();
        if (actor != null && (actor.getRole() == Role.ADMIN
                || (actor.getRole() == Role.TENANT_ADMIN
                    && actor.getOrgId() != null && actor.getOrgId().equals(user.getOrgId())))) {
            return;
        }
        throw new AccessDeniedException("not allowed to manage limits for user " + user.getId());
    }

    private static GatewayUserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
    }
}
