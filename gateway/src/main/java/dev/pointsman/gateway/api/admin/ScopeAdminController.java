package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.authz.Authz;
import dev.pointsman.gateway.core.grant.Grant;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.principal.PrincipalRef;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import dev.pointsman.gateway.core.store.CoreStore;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import dev.pointsman.gateway.tenancy.GatewayUserPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The tree becomes authorable (Arc A): scope creation at any depth, and grant management with
 * the delegation rule enforced.
 *
 * <p><b>This is the first surface where the tree is the ONLY decider.</b> Every other admin
 * endpoint authorizes through the ControlPlaneAuthz seam, whose target addressing is the old
 * world's (ROOT, ORG, WORKSPACE) - a vocabulary that cannot name a scope three levels down a
 * tree it does not know exists. These endpoints authorize natively: load the path, load the
 * actor's grants, ask {@link Authz}. No shadow, no fallback, no old-world safety net - which is
 * why the delegation mutation on this class is non-negotiable rather than nice-to-have.
 *
 * <p><b>Kind follows from position, never from the caller.</b> A scope under the platform root
 * is a TENANT; a scope under anything else is a GROUP. Letting the caller supply the kind would
 * let them place a TENANT mid-tree, and the tenant wall is the one guarantee the whole design
 * hangs off.
 *
 * <p><b>Depth is policy, not schema.</b> The store accepts any depth; this controller enforces a
 * CONFIGURED maximum below the tenant (default 2) and refuses past it naming the property, so a
 * deployment that needs a deeper tree changes a number, not a schema. Above three it also warns:
 * deeper works, deeper is harder to reason about, and the effective-policy explanation UI is
 * designed for three and degrades past it. A hard cap in code would reintroduce the exact wall
 * this arc exists to remove, one level further out.
 */
@RestController
@RequestMapping("/admin/scopes")
public class ScopeAdminController {

    private static final Logger log = LoggerFactory.getLogger(ScopeAdminController.class);

    /** Warn (never refuse) above this many levels below the tenant - the reasoning is UX, not
     *  correctness, so it is a fixed advisory line rather than configuration. */
    private static final int WARN_DEPTH_BELOW_TENANT = 3;

    private final CoreStore store;
    private final AdminAuditor auditor;
    private final dev.pointsman.gateway.identity.IdentityAdminService identityAdmin;
    private final int maxDepthBelowTenant;

    public ScopeAdminController(CoreStore store, AdminAuditor auditor,
                                dev.pointsman.gateway.identity.IdentityAdminService identityAdmin,
                                @Value("${pointsman.scopes.max-depth-below-tenant:2}") int maxDepthBelowTenant) {
        this.store = store;
        this.auditor = auditor;
        this.identityAdmin = identityAdmin;
        this.maxDepthBelowTenant = maxDepthBelowTenant;
    }

    // -- wire shapes ---------------------------------------------------------------------

    public record CreateScopeRequest(@JsonProperty("parent_id") UUID parentId,
                                     @NotBlank String name,
                                     @NotBlank String slug) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ScopeResponse(UUID id, @JsonProperty("parent_id") UUID parentId, String kind,
                                String name, String slug, int depth,
                                @JsonProperty("depth_below_tenant") Integer depthBelowTenant,
                                String status, List<String> warnings) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TreeNode(UUID id, String kind, String name, String slug, int depth,
                           String status, List<TreeNode> children) { }

    public record CreateGrantRequest(@JsonProperty("principal_id") UUID principalId,
                                     @NotBlank String role,
                                     @JsonProperty("expires_at") Instant expiresAt) { }

    public record GrantResponse(UUID id, @JsonProperty("principal_id") UUID principalId,
                                @JsonProperty("scope_id") UUID scopeId, String role,
                                @JsonProperty("expires_at") Instant expiresAt,
                                @JsonProperty("granted_by") UUID grantedBy,
                                @JsonProperty("created_at") Instant createdAt) { }

    // -- scopes --------------------------------------------------------------------------

    /** The tree's entry point: the platform root, for a UI that starts at the top. */
    @GetMapping("/root")
    public ScopeResponse root() {
        CoreStore.ScopeDetails root = store.root()
                .orElseThrow(() -> AdminException.notFound("no platform root scope is projected"));
        requireAtScope(root.id(), Role.VIEWER);
        return toResponse(root, null, List.of());
    }

    /** One scope with its whole subtree - trees are small and the UI wants them whole. */
    @GetMapping("/{id}/tree")
    public TreeNode tree(@PathVariable UUID id) {
        CoreStore.ScopeDetails scope = store.scopeDetails(id)
                .orElseThrow(() -> AdminException.notFound("unknown scope " + id));
        requireAtScope(id, Role.VIEWER);
        return subtree(scope);
    }

    /**
     * Creates a scope under any scope, at any depth the configured policy allows. OWNER at the
     * parent, because handing out structure is delegation-shaped power (design Part 5: ADMIN
     * configures, OWNER creates scopes and hands out access).
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ScopeResponse create(@Valid @RequestBody CreateScopeRequest request) {
        if (request.parentId() == null) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "parent_id is required - the platform root exists once and is never created here");
        }
        ScopePath parentPath = store.loadPath(request.parentId())
                .orElseThrow(() -> AdminException.notFound("unknown parent scope " + request.parentId()));
        requireOnPath(parentPath, Role.OWNER);

        // Kind from position - the caller never says.
        ScopeRef.Kind kind = parentPath.target().kind() == ScopeRef.Kind.PLATFORM
                ? ScopeRef.Kind.TENANT : ScopeRef.Kind.GROUP;

        // Depth policy. tenantIndex counts how many levels the PARENT sits below its tenant;
        // the child sits one deeper. A TENANT itself has no tenant above it and no depth rule.
        List<String> warnings = new ArrayList<>();
        if (kind == ScopeRef.Kind.GROUP) {
            int parentLevelsBelowTenant = levelsBelowTenant(parentPath);
            int childDepthBelowTenant = parentLevelsBelowTenant + 1;
            if (childDepthBelowTenant > maxDepthBelowTenant) {
                throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                        "scope would sit " + childDepthBelowTenant + " levels below its tenant; the "
                        + "configured maximum is " + maxDepthBelowTenant
                        + " (pointsman.scopes.max-depth-below-tenant). Deeper trees work - raise the "
                        + "number if you need one.");
            }
            if (childDepthBelowTenant > WARN_DEPTH_BELOW_TENANT) {
                String warning = "this scope sits " + childDepthBelowTenant + " levels below its "
                        + "tenant. Deeper works, but every level multiplies what an administrator "
                        + "holds in their head answering 'who can see this', and the effective-policy "
                        + "explanation screens are designed for three levels and degrade past that.";
                warnings.add(warning);
                log.warn("[scopes] {}", warning);
            }
        }

        UUID actor = actorAccountId();
        try {
            ScopeRef created = store.createScope(request.parentId(), kind, request.name(),
                    request.slug(), actor, Instant.now());
            auditor.record("scope.create", "SCOPE", created.id(),
                    java.util.Map.of("parent_id", request.parentId().toString(),
                            "kind", kind.name(), "slug", request.slug()));
            CoreStore.ScopeDetails details = store.scopeDetails(created.id()).orElseThrow();
            Integer below = kind == ScopeRef.Kind.GROUP ? levelsBelowTenant(parentPath) + 1 : 0;
            return toResponse(details, below, warnings);
        } catch (IllegalArgumentException invalid) {
            // The store's own refusals (sibling slug collision, tenant placement) become 400s
            // with the store's message - it already says exactly what is wrong.
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error", invalid.getMessage());
        }
    }

    // -- grants --------------------------------------------------------------------------

    @GetMapping("/{id}/grants")
    public List<GrantResponse> grantsAt(@PathVariable UUID id) {
        store.scopeDetails(id).orElseThrow(() -> AdminException.notFound("unknown scope " + id));
        requireAtScope(id, Role.VIEWER);
        return store.grantsAtScope(id).stream()
                .map(g -> new GrantResponse(g.id(), g.principalId(), g.scopeId(), g.role().name(),
                        g.expiresAt(), g.grantedBy(), g.createdAt()))
                .toList();
    }

    /**
     * Creates a grant, enforced by {@link Authz#mayGrant}: an actor may grant only a role at or
     * below their own strongest role on the target path, and only where they hold anything at
     * all. This check IS the hierarchy - without it an ADMIN promotes themselves to OWNER and
     * every level above them is decorative. It is deliberately the domain function rather than a
     * reimplementation: one delegation rule, tested exhaustively where it lives.
     */
    @PostMapping("/{id}/grants")
    @ResponseStatus(HttpStatus.CREATED)
    public GrantResponse grant(@PathVariable UUID id, @Valid @RequestBody CreateGrantRequest request) {
        if (request.principalId() == null) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "principal_id is required");
        }
        Role role = parseRole(request.role());
        ScopePath targetPath = store.loadPath(id)
                .orElseThrow(() -> AdminException.notFound("unknown scope " + id));
        PrincipalRef grantee = store.findPrincipal(request.principalId())
                .orElseThrow(() -> AdminException.notFound("unknown principal " + request.principalId()));

        // Design 1.3: no grant below the platform may span two tenants. Without this refusal the
        // write ACCEPTS a grant the tenant wall then nullifies on every decision - a decorative
        // grant, which is the UI lying about who can do what. A null-tenant principal is platform
        // staff and acts through grants AT the root; a tenant principal is granted only inside
        // its own tenant.
        if (!java.util.Objects.equals(targetPath.tenantId(), grantee.tenantId())) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "a grant below the platform root may not span tenants: the principal belongs to "
                    + (grantee.tenantId() == null ? "the platform" : "tenant " + grantee.tenantId())
                    + ", the scope to "
                    + (targetPath.tenantId() == null ? "the platform" : "tenant " + targetPath.tenantId())
                    + ". Platform staff act through grants at the root; tenant members are granted "
                    + "inside their tenant.");
        }

        Actor actor = requireActor();
        // AdminException rather than AccessDeniedException: the global handler flattens the
        // latter to a bare "Access denied" (right for the filter chain, which must not explain
        // itself). A delegation refusal is a teaching surface - the words must reach the wire.
        if (!Authz.mayGrant(actor.principal(), actor.grants(), targetPath, role, Instant.now())) {
            throw new AdminException(HttpStatus.FORBIDDEN, "permission_error",
                    "Access denied: you may grant only a role at or below "
                    + "your own strongest role at this scope, and only at a scope on your own path");
        }
        UUID grantId;
        try {
            grantId = store.createGrant(request.principalId(), id, role, "DIRECT",
                    request.expiresAt(), actor.principal().id(), Instant.now());
        } catch (IllegalStateException duplicate) {
            // the store's duplicate refusal is a client conflict, not an upstream failure
            throw new AdminException(HttpStatus.CONFLICT, "invalid_request_error",
                    duplicate.getMessage());
        }
        auditor.record("grant.create", "SCOPE", id,
                java.util.Map.of("principal_id", request.principalId().toString(), "role", role.name()));
        CoreStore.GrantRow row = store.findGrant(grantId).orElseThrow();
        return new GrantResponse(row.id(), row.principalId(), row.scopeId(), row.role().name(),
                row.expiresAt(), row.grantedBy(), row.createdAt());
    }

    /** Revocation is delegation too: you may revoke exactly what you could have granted. */
    @DeleteMapping("/grants/{grantId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable UUID grantId) {
        CoreStore.GrantRow row = store.findGrant(grantId)
                .orElseThrow(() -> AdminException.notFound("unknown grant " + grantId));
        ScopePath path = store.loadPath(row.scopeId())
                .orElseThrow(() -> AdminException.notFound("the grant's scope no longer exists"));
        Actor actor = requireActor();
        if (!Authz.mayGrant(actor.principal(), actor.grants(), path, row.role(), Instant.now())) {
            throw new AdminException(HttpStatus.FORBIDDEN, "permission_error",
                    "Access denied: revoking a role requires the same standing as granting it");
        }
        store.revokeGrant(grantId, Instant.now());
        auditor.record("grant.revoke", "SCOPE", row.scopeId(),
                java.util.Map.of("grant_id", grantId.toString(), "role", row.role().name()));
    }

    // -- limit rules at a tree scope (Arc A: the scope-addressed rule door) ----------------

    /**
     * The same rule machinery the org and app doors use - dedup by counter shape, restrict-only
     * clamp against every ancestor, audit, reload - addressed by a TREE scope. Without this door
     * there is nothing to attach a budget to at an authored scope, and "the tree becomes
     * authorable" would stop one step short of meaning anything.
     */
    @PostMapping("/{id}/rules")
    @ResponseStatus(HttpStatus.CREATED)
    public LimitRuleWire.LimitRuleResponse createRule(@PathVariable UUID id,
                                        @RequestBody LimitRuleWire.CreateLimitRuleRequest request) {
        requireAtScope(id, Role.ADMIN);
        var created = identityAdmin.createLimitRule("scope", id, request.toDraft());
        return LimitRuleWire.LimitRuleResponse.from(
                new dev.pointsman.gateway.identity.IdentityAdminService.ScopedRule(created, null, null));
    }

    @GetMapping("/{id}/rules")
    public List<LimitRuleWire.LimitRuleResponse> listRules(@PathVariable UUID id) {
        requireAtScope(id, Role.VIEWER);
        return identityAdmin.listLimitRules("scope", id).stream()
                .map(LimitRuleWire.LimitRuleResponse::from).toList();
    }

    @DeleteMapping("/{id}/rules/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteRule(@PathVariable UUID id, @PathVariable UUID ruleId) {
        requireAtScope(id, Role.ADMIN);
        identityAdmin.deleteLimitRule("scope", id, ruleId);
    }

    // -- the resolver preview ---------------------------------------------------------------

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PreviewRule(UUID id, String amount, String value, String window,
                              String action, @JsonProperty("subject") String subject) { }

    public record PreviewLevel(@JsonProperty("scope_id") UUID scopeId, String kind, String name,
                               int depth, List<PreviewRule> rules) { }

    public record PreviewBinding(String amount, @JsonProperty("scope_id") UUID scopeId,
                                 @JsonProperty("rule_id") UUID ruleId, String value,
                                 @JsonProperty("scope_name") String scopeName) { }

    public record PreviewResponse(List<PreviewLevel> levels, List<PreviewBinding> binding) { }

    /**
     * The effective-limits view over the REAL path: every level from the target up to the root,
     * each level's rules, and per amount WHICH LEVEL BINDS - the minimum among scope-wide rules,
     * because enforcement checks every level independently and min wins. This is the read Arc D
     * will serve on the request path; here it is the proof that a value set at any depth is
     * resolved, and that the binding one is named rather than inferred.
     */
    @GetMapping("/{id}/limits/preview")
    public PreviewResponse preview(@PathVariable UUID id) {
        requireAtScope(id, Role.VIEWER);
        ScopePath path = store.loadPath(id)
                .orElseThrow(() -> AdminException.notFound("unknown scope " + id));

        List<PreviewLevel> levels = new ArrayList<>();
        java.util.Map<String, PreviewBinding> binding = new java.util.LinkedHashMap<>();
        for (ScopeRef ref : path.fromTargetToRoot()) {
            CoreStore.ScopeDetails details = store.scopeDetails(ref.id()).orElse(null);
            List<PreviewRule> rows = new ArrayList<>();
            for (var scoped : identityAdmin.listLimitRules("scope", ref.id())) {
                var rule = scoped.rule();
                if (!rule.scopeId().equals(ref.id())) {
                    continue;   // listLimitRules includes inherited rows; each level shows its OWN
                }
                String value = rule.budget().stripTrailingZeros().toPlainString();
                boolean scopeWide = rule.actionAppliesTo() == dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE;
                String window = rule.window() == null ? null
                        : rule.window().kind().name() + " " + rule.window().count() + " "
                          + rule.window().unit().name();
                rows.add(new PreviewRule(rule.id(), rule.amount().name(), value, window,
                        rule.action().name(), rule.actionAppliesTo().name()));
                if (scopeWide) {
                    PreviewBinding current = binding.get(rule.amount().name());
                    if (current == null
                            || new java.math.BigDecimal(value).compareTo(new java.math.BigDecimal(current.value())) < 0) {
                        binding.put(rule.amount().name(), new PreviewBinding(rule.amount().name(),
                                ref.id(), rule.id(), value, details == null ? null : details.name()));
                    }
                }
            }
            levels.add(new PreviewLevel(ref.id(),
                    details == null ? ref.kind().name() : details.kind().name(),
                    details == null ? null : details.name(),
                    details == null ? -1 : details.depth(), rows));
        }
        return new PreviewResponse(levels, List.copyOf(binding.values()));
    }

    // -- the native authorization, shared -------------------------------------------------

    private record Actor(PrincipalRef principal, List<Grant> grants) { }

    /**
     * The acting admin as a CORE principal. Same-id projection means the account id IS the
     * principal id; an account with no projected principal cannot use this surface at all,
     * and the refusal says so rather than pretending it is a permissions problem.
     */
    private Actor requireActor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p)) {
            throw new AccessDeniedException("Access denied");
        }
        PrincipalRef principal = store.findPrincipal(p.getAccountId())
                .orElseThrow(() -> new AdminException(HttpStatus.FORBIDDEN, "permission_error",
                        "Access denied: this account has no projected principal, so the scope "
                        + "tree cannot answer for it"));
        return new Actor(principal, store.aliveGrantsFor(principal.id(), Instant.now()));
    }

    private UUID actorAccountId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p
                ? p.getAccountId() : null;
    }

    private void requireAtScope(UUID scopeId, Role minimum) {
        ScopePath path = store.loadPath(scopeId)
                .orElseThrow(() -> AdminException.notFound("unknown scope " + scopeId));
        requireOnPath(path, minimum);
    }

    private void requireOnPath(ScopePath path, Role minimum) {
        Actor actor = requireActor();
        if (!Authz.allow(actor.principal(), actor.grants(), path, minimum, Instant.now())) {
            throw new AccessDeniedException("Access denied");
        }
    }

    // -- small helpers --------------------------------------------------------------------

    /** How many levels below its tenant the path's target sits; 0 when the target IS the
     *  tenant, and 0 for the platform root itself (no tenant above it, no depth rule). */
    private static int levelsBelowTenant(ScopePath path) {
        List<ScopeRef> refs = path.fromTargetToRoot();
        for (int i = 0; i < refs.size(); i++) {
            if (refs.get(i).kind() == ScopeRef.Kind.TENANT) {
                return i;
            }
        }
        return 0;
    }

    private TreeNode subtree(CoreStore.ScopeDetails scope) {
        List<TreeNode> children = store.childrenDetails(scope.id()).stream()
                .map(this::subtree)
                .toList();
        return new TreeNode(scope.id(), scope.kind().name(), scope.name(), scope.slug(),
                scope.depth(), scope.status(), children.isEmpty() ? null : children);
    }

    private static ScopeResponse toResponse(CoreStore.ScopeDetails d, Integer depthBelowTenant,
                                            List<String> warnings) {
        return new ScopeResponse(d.id(), d.parentId(), d.kind().name(), d.name(), d.slug(),
                d.depth(), depthBelowTenant, d.status(),
                warnings == null || warnings.isEmpty() ? null : warnings);
    }

    private static Role parseRole(String role) {
        try {
            return Role.valueOf(role.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException bad) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "unknown role '" + role + "' (OWNER|ADMIN|DEVELOPER|VIEWER)");
        }
    }
}
