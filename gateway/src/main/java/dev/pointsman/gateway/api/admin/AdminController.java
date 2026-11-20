package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.shadow.ShadowAuthz.TargetKind;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.tenancy.AdminAccountService;
import dev.pointsman.gateway.tenancy.AdminAuditEventRepository;
import dev.pointsman.gateway.tenancy.ControlPlaneAuthz;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The control-plane REST API, mounted at {@code /admin/**} and gated by an authenticated
 * control-plane account (HTTP Basic — see {@code SecurityConfig}). Every endpoint states its
 * check inline through the authorization seam (CORE-4; no {@code @PreAuthorize} remains):
 *
 * <ul>
 *   <li>{@code ADMIN} — global; can call any endpoint.</li>
 *   <li>{@code TENANT_ADMIN} — can issue/list keys and read usage only for their own org
 *       (enforced by comparing {@code authentication.principal.orgId} with the path variable).
 *       Global operations (list/create organizations, revoke arbitrary keys, manage accounts) are
 *       ADMIN-only.</li>
 *   <li>{@code VIEWER} — read-only: {@code GET} endpoints for their own org.</li>
 * </ul>
 *
 * <h2>Endpoints</h2>
 * <ul>
 *   <li>{@code POST   /admin/organizations}                 — create an organization (ADMIN)</li>
 *   <li>{@code GET    /admin/organizations}                 — list all organizations (ADMIN)</li>
 *   <li>{@code POST   /admin/organizations/{orgId}/keys}    — issue an API key (ADMIN or own TENANT_ADMIN)</li>
 *   <li>{@code GET    /admin/organizations/{orgId}/keys}    — list an org's keys (ADMIN or own TENANT_ADMIN/VIEWER)</li>
 *   <li>{@code DELETE /admin/keys/{keyId}}                  — revoke a key (ADMIN)</li>
 *   <li>{@code GET    /admin/usage?org=<uuid>}              — calendar-month spend vs budget (ADMIN or own org)</li>
 *   <li>{@code POST   /admin/users}                         — create a control-plane account (ADMIN)</li>
 *   <li>{@code GET    /admin/users}                         — list all accounts (ADMIN)</li>
 *   <li>{@code PATCH  /admin/users/{id}}                    — enable/disable or reset password (ADMIN)</li>
 * </ul>
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final IdentityAdminService identityAdmin;
    private final AdminAccountService accounts;
    private final AdminAuditEventRepository audits;
    private final dev.pointsman.gateway.identity.ApiKeyRepository apiKeys;
    private final dev.pointsman.gateway.identity.LimitClamp limitClamp;
    private final dev.pointsman.gateway.identity.LimitRuleReads limitReads;   // the DTOs' limit values, from rules
    private final dev.pointsman.gateway.tenancy.BudgetRollupReader rollupReader;
    private final dev.pointsman.gateway.retention.RetentionService retention;
    private final ControlPlaneAuthz authz;
    private final long defaultRotationGraceHours;

    public AdminController(IdentityAdminService identityAdmin, AdminAccountService accounts,
                           AdminAuditEventRepository audits, dev.pointsman.gateway.identity.ApiKeyRepository apiKeys,
                           dev.pointsman.gateway.identity.LimitClamp limitClamp,
                           dev.pointsman.gateway.identity.LimitRuleReads limitReads,
                           dev.pointsman.gateway.tenancy.BudgetRollupReader rollupReader,
                           dev.pointsman.gateway.retention.RetentionService retention,
                           ControlPlaneAuthz authz,
                           @Value("${pointsman.auth.rotation.default-grace-hours:24}") long defaultRotationGraceHours) {
        this.identityAdmin = identityAdmin;
        this.accounts = accounts;
        this.audits = audits;
        this.apiKeys = apiKeys;
        this.limitClamp = limitClamp;
        this.limitReads = limitReads;
        this.rollupReader = rollupReader;
        this.retention = retention;
        this.authz = authz;
        this.defaultRotationGraceHours = defaultRotationGraceHours;
    }


    // ── Organizations ───────────────────────────────────────────────────────────

    @PostMapping("/organizations")
    @ResponseStatus(HttpStatus.CREATED)
    public OrganizationResponse createOrganization(@Valid @RequestBody CreateOrganizationRequest request) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        var created = identityAdmin.createOrganization(request.name(),
                new IdentityAdminService.LimitSpec(null, null, request.maxBudget(), null, null));
        return OrganizationResponse.from(created, limitReads.of("org", created.getId()));
    }

    /** Slice 1a — the tenant roster: paginated, name-searched, sorted (name / created_at), with
     *  batched per-page apps/keys counts. ADMIN-only: it is the one list that spans all tenants. */
    private static final Map<String, String> ORG_SORT = Map.of("name", "name", "created_at", "createdAt");

    @GetMapping("/organizations")
    public PageResponse<OrganizationResponse> listOrganizations(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        Pageable pageable = AdminPaging.of(page, size, sort, ORG_SORT,
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<dev.pointsman.gateway.identity.Organization> result = identityAdmin.pageOrganizations(search, pageable);
        List<UUID> ids = result.getContent().stream().map(dev.pointsman.gateway.identity.Organization::getId).toList();
        Map<UUID, Long> apps = identityAdmin.appCountsByOrg(ids);
        Map<UUID, Long> keys = identityAdmin.keyCountsByOrg(ids);
        Map<UUID, Long> usersC = identityAdmin.userCountsByOrg(ids);   // Slice 1b: the Users column goes live
        // Slice 2b: an org's only ceiling is the engine global — resolved ONCE for the page (O(page)).
        var ceiling = limitClamp.ceilingFor(null, null, null);
        // Slice 3c: the batched rollup spend for this page, anchored to the latest window (O(page), one query).
        var pr = rollupReader.pageRollup("ORG", ids, java.time.Instant.now());
        var ownMap = limitReads.ofAll("org", ids);   // ONE query for the page (O(page) discipline)
        return PageResponse.of(result, o -> {
                var own = ownMap.getOrDefault(o.getId(), dev.pointsman.gateway.identity.LimitRuleReads.LimitValues.NONE);
                return OrganizationResponse.from(o, own,
                        apps.getOrDefault(o.getId(), 0L), keys.getOrDefault(o.getId(), 0L),
                        usersC.getOrDefault(o.getId(), 0L),
                        limitClamp.effectiveWith(ceiling, own.rpm(), own.tpm(), own.budget(),
                                o.getConcurrencyLimit()),
                        pr.of(o.getId()));
                },
                pr.asOf(), pr.staleWindow());
    }

    /** One org (breadcrumb name lookup). ADMIN, or a TENANT_ADMIN/VIEWER reading their OWN org. */
    @GetMapping("/organizations/{orgId}")
    public OrganizationResponse getOrganization(@PathVariable UUID orgId) {
        authz.requireAtLeast("admin.org.read", TargetKind.ORG, orgId, Role.VIEWER,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER));
        return OrganizationResponse.from(identityAdmin.getOrganization(orgId), limitReads.of("org", orgId));
    }

    /** P5a: the FULL five-field limit replace ({@code null} = uncapped) — the one Control editor.
     *  Rides {@link IdentityAdminService#updateOrganizationLimits}: same-tx audit
     *  ({@code org.update_limits}) + after-commit key-hash fan-out, so changes bite immediately
     *  (a limit change that waits out a cache TTL would be a quiet lie). */
    public record OrgLimitsRequest(
            @com.fasterxml.jackson.annotation.JsonProperty("rpm_limit") Integer rpmLimit,
            @com.fasterxml.jackson.annotation.JsonProperty("tpm_limit") Integer tpmLimit,
            @com.fasterxml.jackson.annotation.JsonProperty("max_budget") java.math.BigDecimal maxBudget,
            @com.fasterxml.jackson.annotation.JsonProperty("concurrency_limit") Integer concurrencyLimit,
            @com.fasterxml.jackson.annotation.JsonProperty("budget_window") dev.pointsman.gateway.tenancy.BudgetReset budgetWindow) { }

    @PutMapping("/organizations/{orgId}/limits")
    public OrganizationResponse updateOrganizationLimits(@PathVariable UUID orgId,
                                                         @RequestBody OrgLimitsRequest request) {
        authz.requireAtLeast("admin.orgs", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return OrganizationResponse.from(identityAdmin.updateOrganizationLimits(orgId,
                new IdentityAdminService.LimitSpec(request.rpmLimit(), request.tpmLimit(),
                        request.maxBudget(), request.concurrencyLimit(), request.budgetWindow())),
                limitReads.of("org", orgId));
    }

    /** Retention-a: the org's operational-data retention. {@code null} = gateway default (365). Floor 30,
     *  REJECTED below (400 naming the floor — never clamped; the V21 rule). Rides
     *  {@link IdentityAdminService#updateOrganizationRetention}: same-tx audit ({@code org.update_retention}),
     *  no key fan-out (read nightly by the retention job, never on the request path). */
    public record OrgRetentionRequest(
            @com.fasterxml.jackson.annotation.JsonProperty("retention_days") Integer retentionDays) { }

    @PutMapping("/organizations/{orgId}/retention")
    // Retention-b (RULED): widened from ADMIN-only to the own-org gate — the ADMIN-only gate was
    // an artifact of there being no tenant surface to serve, not a considered restriction. The
    // blast radius was fenced by retention-a before the UI existed (usage_events ignores the
    // tenant knob; decision_log is operator-capped; budget_rollup is display-only) and retention-b
    // added the ceiling, so a tenant governs only their own operational records, floor-and-
    // ceiling-bounded. Foreign orgs are REJECTED (403), never scoped down.
    public OrganizationResponse updateOrganizationRetention(@PathVariable UUID orgId,
                                                            @RequestBody OrgRetentionRequest request) {
        authz.requireAtLeast("admin.org.retention", TargetKind.ORG, orgId, Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        return OrganizationResponse.from(identityAdmin.updateOrganizationRetention(orgId, request.retentionDays()),
                limitReads.of("org", orgId));
    }

    /** Retention-b1: what is ACTUALLY kept for this org, by whom, for how long — every effective
     *  resolved server-side (the two-effectives law: the FE renders, never recomputes). Operator
     *  windows ride read-only by construction: no write path exists for them here or anywhere. */
    public record RetentionEffectiveResponse(
            @com.fasterxml.jackson.annotation.JsonProperty("configured") Integer configured,
            @com.fasterxml.jackson.annotation.JsonProperty("defaulted") boolean defaulted,
            @com.fasterxml.jackson.annotation.JsonProperty("days") int days,
            @com.fasterxml.jackson.annotation.JsonProperty("floor") int floor,
            @com.fasterxml.jackson.annotation.JsonProperty("max") int max,
            @com.fasterxml.jackson.annotation.JsonProperty("spend_rollups_days") int spendRollupsDays,
            @com.fasterxml.jackson.annotation.JsonProperty("routing_decisions") RoutingDecisions routingDecisions,
            @com.fasterxml.jackson.annotation.JsonProperty("operator") OperatorWindows operator) { }

    /** The cap state, resolved server-side: {@code capped} only when the cap actually bites;
     *  {@code cap_days} null when uncapped ({@code cap ≤ 0} — the tenant value governs alone). */
    public record RoutingDecisions(
            @com.fasterxml.jackson.annotation.JsonProperty("days") int days,
            @com.fasterxml.jackson.annotation.JsonProperty("capped") boolean capped,
            @com.fasterxml.jackson.annotation.JsonProperty("cap_days") Integer capDays) { }

    /** One field per knob, ALWAYS — a coincidence of values is not a shared meaning. */
    public record OperatorWindows(
            @com.fasterxml.jackson.annotation.JsonProperty("usage_events_days") int usageEventsDays,
            @com.fasterxml.jackson.annotation.JsonProperty("guardrail_compliance_days") int guardrailComplianceDays,
            @com.fasterxml.jackson.annotation.JsonProperty("guardrail_flag_days") int guardrailFlagDays,
            @com.fasterxml.jackson.annotation.JsonProperty("guardrail_degraded_days") int guardrailDegradedDays) { }

    @GetMapping("/organizations/{orgId}/retention/effective")
    public RetentionEffectiveResponse effectiveRetention(@PathVariable UUID orgId) {
        // the old expression admits TENANT_ADMIN only - a read with an ADMIN floor, recorded
        // in the inventory as a candidate post-migration correction, converted as it IS
        authz.requireAtLeast("admin.org.retention", TargetKind.ORG, orgId, Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        Integer configured = identityAdmin.getOrganization(orgId).getRetentionDays();
        int days = configured != null ? configured : retention.tenantDefaultDays();
        dev.pointsman.gateway.retention.RetentionService.DecisionEffective decision =
                retention.effectiveDecisionRetention(configured);
        return new RetentionEffectiveResponse(configured, configured == null, days,
                dev.pointsman.gateway.retention.RetentionService.TENANT_FLOOR_DAYS, retention.tenantMaxDays(),
                days,   // budget_rollup: the tenant value, uncapped (retention-a's ruling)
                new RoutingDecisions(decision.days(), decision.capped(), decision.capDays()),
                new OperatorWindows(retention.usageEventsDays(), retention.guardrailComplianceDays(),
                        retention.guardrailFlagDays(), retention.guardrailDegradedDays()));
    }

    /** The org's set + effective limits (its only ceiling is the engine global). Same read scope as GET org. */
    @GetMapping("/organizations/{orgId}/effective-limits")
    public dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveOrgLimits(@PathVariable UUID orgId) {
        authz.requireAtLeast("admin.org.read", TargetKind.ORG, orgId, Role.VIEWER,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER));
        return identityAdmin.effectiveOrgLimits(orgId);
    }

    // ── API keys ────────────────────────────────────────────────────────────────

    @PostMapping("/organizations/{orgId}/keys")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedKeyResponse issueKey(@PathVariable UUID orgId,
                                      @RequestBody(required = false) IssueKeyRequest request) {
        authz.requireAtLeast("admin.org.keys", TargetKind.ORG, orgId, Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        IssueKeyRequest body = request == null ? IssueKeyRequest.empty() : request;
        IdentityAdminService.IssuedKey issued = identityAdmin.issueKey(body.toSpec(orgId, Sessions.accountId()));
        return IssuedKeyResponse.from(issued.key(), limitReads.of("key", issued.key().getId()), issued.rawKey());
    }

    /** Slice 1a — an org's keys: paginated, searched (prefix/label), sorted by created_at. */
    private static final Map<String, String> KEY_SORT = Map.of("created_at", "createdAt");

    @GetMapping("/organizations/{orgId}/keys")
    public PageResponse<KeyResponse> listKeys(
            @PathVariable UUID orgId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + AdminPaging.DEFAULT_PAGE_SIZE) int size) {
        authz.requireAtLeast("admin.org.keys", TargetKind.ORG, orgId, Role.VIEWER,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER));
        Pageable pageable = AdminPaging.of(page, size, sort, KEY_SORT,
                Sort.by(Sort.Direction.DESC, "createdAt"));
        var keyPage = identityAdmin.pageKeysByOrg(orgId, search, pageable);
        var keyOwn = limitReads.ofAll("key",
                keyPage.getContent().stream().map(dev.pointsman.gateway.identity.ApiKey::getId).toList());
        // V34 surface: whose - one batched username read for the page's personal keys (O(page)).
        var owners = accounts.usernamesOf(
                keyPage.getContent().stream().map(dev.pointsman.gateway.identity.ApiKey::getOwnerAccountId).toList());
        return PageResponse.of(keyPage,
                k -> KeyResponse.from(k, keyOwn.getOrDefault(k.getId(), dev.pointsman.gateway.identity.LimitRuleReads.LimitValues.NONE),
                        owners.get(k.getOwnerAccountId())));
    }

    public record KeyInventoryResponse(List<KeyResponse> items, long total, int page, int size,
            @com.fasterxml.jackson.annotation.JsonProperty("unclassified_total") long unclassifiedTotal) { }

    /** Complete scoped browse surface; the debt count covers the organization, not just this page. */
    @GetMapping("/organizations/{orgId}/keys/browse")
    public KeyInventoryResponse browseKeys(@PathVariable UUID orgId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(defaultValue = "") String search,
            @RequestParam(defaultValue = "false") boolean unclassified) {
        authz.requireAtLeast("admin.org.keys", TargetKind.ORG, orgId, Role.VIEWER,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER));
        var inventory = identityAdmin.browseKeys(orgId, page, size, search, unclassified);
        var result = inventory.page();
        var limits = limitReads.ofAll("key", result.getContent().stream().map(dev.pointsman.gateway.identity.ApiKey::getId).toList());
        var owners = accounts.usernamesOf(result.getContent().stream().map(dev.pointsman.gateway.identity.ApiKey::getOwnerAccountId).toList());
        return new KeyInventoryResponse(result.getContent().stream().map(k -> KeyResponse.from(k,
                limits.getOrDefault(k.getId(), dev.pointsman.gateway.identity.LimitRuleReads.LimitValues.NONE),
                owners.get(k.getOwnerAccountId()))).toList(), result.getTotalElements(), page, size, inventory.unclassified());
    }

    // ── S2 allow-policy writes (Spine ①) ────────────────────────────────────────

    /** Body for the per-level allow-policy write. */
    public record AllowPolicyRequest(
            @com.fasterxml.jackson.annotation.JsonProperty("allow_policy") String allowPolicy,
            @com.fasterxml.jackson.annotation.JsonProperty("allowed_models") List<String> allowedModels) { }

    /** The write result: 200 + hygiene warnings (shadowed grants / dangling names, D-S2-4). */
    public record AllowPolicyResponse(String level, UUID id, String allowPolicy,
                                      List<String> allowedModels, List<String> warnings) { }

    /**
     * Authors one scope level's allow policy ({@code org|app|user|key}). EXPLICIT requires a
     * non-empty set (400 {@code allowlist_empty_invalid} otherwise — REQ-S2-04); warnings never
     * fail the write.
     */
    @PutMapping("/allow-policy/{level}/{id}")
    public AllowPolicyResponse updateAllowPolicy(@PathVariable String level, @PathVariable UUID id,
                                                 @RequestBody AllowPolicyRequest request) {
        authz.requireAtLeast("admin.allow-policy", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        IdentityAdminService.Level parsedLevel;
        try {
            parsedLevel = IdentityAdminService.Level.valueOf(level.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException bad) {
            throw new dev.pointsman.gateway.tenancy.AdminException(HttpStatus.BAD_REQUEST,
                    "invalid_request_error", "unknown scope level '" + level + "' (org|app|user|key)");
        }
        // Until 2026-09-04 anything that was not the word EXPLICIT became INHERIT: a misspelled
        // restrictive policy silently became the permissive one, and the V11 CHECK on the column
        // could never fire because the code normalised first. Absent still means INHERIT (the
        // documented default); any other value is refused through the vocabulary helper.
        String policy = IdentityAdminService.closedVocab("allow_policy", request.allowPolicy(),
                "explicit", "inherit");
        dev.pointsman.gateway.identity.AllowPolicyKind kind = "explicit".equals(policy)
                ? dev.pointsman.gateway.identity.AllowPolicyKind.EXPLICIT
                : dev.pointsman.gateway.identity.AllowPolicyKind.INHERIT;
        IdentityAdminService.PolicyWrite<?> write =
                identityAdmin.updateAllowPolicy(parsedLevel, id, kind, request.allowedModels());
        return new AllowPolicyResponse(level.toLowerCase(java.util.Locale.ROOT), id, kind.name(),
                kind == dev.pointsman.gateway.identity.AllowPolicyKind.EXPLICIT ? request.allowedModels() : null,
                write.warnings());
    }

    /** Body for the per-key resolution/default policy write (null field = clear → global). */
    public record KeyPolicyRequest(
            @com.fasterxml.jackson.annotation.JsonProperty("default_model") String defaultModel,
            @com.fasterxml.jackson.annotation.JsonProperty("unknown_model") String unknownModel,
            @com.fasterxml.jackson.annotation.JsonProperty("on_denied") String onDenied,
            @com.fasterxml.jackson.annotation.JsonProperty("successor_inherits_allowlist") Boolean successorInherits,
            @com.fasterxml.jackson.annotation.JsonProperty("fallback_mode") String fallbackMode,
            @com.fasterxml.jackson.annotation.JsonProperty("route_preference") String routePreference,
            @com.fasterxml.jackson.annotation.JsonProperty("omitted_model") String omittedModel) { }

    /**
     * A key's resolution policy write. Scoped like the key's limits (16 Oct 2026, ruled: a tenant admin governs the keys
     * inside its own boundary): ADMIN, or a TENANT_ADMIN of the key's own org; a foreign-org key 404s exactly like a
     * missing one. The allowed set stays clamped by the levels above, so no value here widens what a key may call.
     */
    @PutMapping("/keys/{keyId}/policy")
    public KeyResponse updateKeyPolicy(@PathVariable UUID keyId, @RequestBody KeyPolicyRequest request) {
        dev.pointsman.gateway.identity.ApiKey key = apiKeys.findById(keyId).orElse(null);
        if (key == null) {
            // a MISSING key keeps the limits write's refusal order: a VIEWER is refused before anything loads
            if (!authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN)) {
                throw new org.springframework.security.access.AccessDeniedException("Access denied");
            }
            throw dev.pointsman.gateway.tenancy.AdminException.notFound("unknown key " + keyId);
        }
        authz.requireAtLeastLayered("admin.keys.policy",
                key.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG, key.getOrgId(),
                Role.ADMIN,   // floor ADMIN either way - the ruled null-org degradation coincides
                authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN),
                authz.oldOrgVisibilityRule(key.getOrgId()), "unknown key " + keyId);
        return KeyResponse.from(identityAdmin.updateKeyPolicy(keyId, request.defaultModel(),
                request.unknownModel(), request.onDenied(), request.successorInherits(),
                request.fallbackMode(), request.routePreference(), request.omittedModel()),
                limitReads.of("key", keyId));
    }

    /**
     * A key's model resolution: per field, the stored value, what requests get, and its source (16 Oct 2026). Read
     * like the key's effective limits: visible = readable.
     */
    @GetMapping("/keys/{keyId}/resolution")
    public KeyResolutionResponse keyResolution(@PathVariable UUID keyId) {
        dev.pointsman.gateway.identity.ApiKey key = apiKeys.findById(keyId)
                .orElseThrow(() -> dev.pointsman.gateway.tenancy.AdminException.notFound("unknown key " + keyId));
        authz.requireAtLeastOrNotFound("admin.keys.read",
                key.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG, key.getOrgId(),
                key.getOrgId() == null ? Role.ADMIN : Role.VIEWER,   // the ruled null-org degradation
                authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER)
                        && authz.oldOrgVisibilityRule(key.getOrgId()),
                "unknown key " + keyId);
        dev.pointsman.gateway.identity.Organization org = key.getOrgId() == null ? null
                : identityAdmin.getOrganization(key.getOrgId());
        return KeyResolutionResponse.of(key, org, gatewayResolution());
    }

    /** The tenant's default model and its reach over the org's active keys. Read like the org itself. */
    @GetMapping("/organizations/{orgId}/default-model")
    public OrgDefaultModelResponse organizationDefaultModel(@PathVariable UUID orgId) {
        authz.requireAtLeast("admin.org.read", TargetKind.ORG, orgId, Role.VIEWER,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER));
        String model = identityAdmin.getOrganization(orgId).getDefaultModel();
        IdentityAdminService.DefaultModelReach reach = identityAdmin.defaultModelReach(orgId);
        return new OrgDefaultModelResponse(orgId, model, known(model),
                gatewayResolution().omittedModel().wireName(),
                reach.active(), reach.inheriting(), reach.ownDefault(), reach.refusing());
    }

    /** Whether a name is a registered model, an alias or a routing group (null when there is no name). */
    private Boolean known(String model) {
        if (model == null) {
            return null;
        }
        var reg = modelRegistry == null ? null : modelRegistry.getIfAvailable();
        var routing = routingProperties == null ? null : routingProperties.getIfAvailable();
        if (reg == null) {
            return null;   // cannot tell: say nothing rather than warn wrongly
        }
        var snapshot = reg.snapshot();
        return snapshot.models().containsKey(model) || snapshot.aliases().containsKey(model)
                || (routing != null && routing.groups() != null && routing.groups().containsKey(model));
    }

    /** The gateway-wide resolution settings, from the admission that applies them (one parse, one truth). */
    private dev.pointsman.gateway.routing.ResolutionPolicy gatewayResolution() {
        return admission.getObject().gatewayResolution();
    }

    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.pipeline.RequestAdmission> admission;
    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> modelRegistry;
    private org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.config.RoutingProperties> routingProperties;

    @org.springframework.beans.factory.annotation.Autowired
    void setResolutionSources(
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.pipeline.RequestAdmission> admission,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> modelRegistry,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.config.RoutingProperties> routingProperties) {
        this.admission = admission;
        this.modelRegistry = modelRegistry;
        this.routingProperties = routingProperties;
    }

    /** V65: the tenant default model for requests that name none (null clears). */
    public record OrgDefaultModelRequest(
            @com.fasterxml.jackson.annotation.JsonProperty("default_model") String defaultModel) { }

    @PutMapping("/organizations/{orgId}/default-model")
    // Same gate as retention: ADMIN, or a TENANT_ADMIN of the org itself - a tenant governs its own default.
    public OrganizationResponse updateOrganizationDefaultModel(@PathVariable UUID orgId,
                                                               @RequestBody OrgDefaultModelRequest request) {
        authz.requireAtLeast("admin.org.default_model", TargetKind.ORG, orgId, Role.ADMIN,
                authz.oldOwnOrgRule(orgId, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN));
        return OrganizationResponse.from(identityAdmin.updateOrganizationDefaultModel(orgId, request.defaultModel()),
                limitReads.of("org", orgId));
    }

    /**
     * Revokes a key. Scoped like rotation and the limit write: ADMIN, or a TENANT_ADMIN revoking a key
     * of their OWN org — a key inside a tenant's boundary is theirs to issue, rotate, limit, and revoke
     * (the operator-only gate was the anomaly: rotation already destroys the working secret, so
     * withholding revoke protected nothing). the loaded key resolves its org since the URL has
     * no org path variable; a foreign-org key 404s exactly like a missing one (no cross-tenant probe).
     */
    @DeleteMapping("/keys/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeKey(@PathVariable UUID keyId) {
        dev.pointsman.gateway.identity.ApiKey key = apiKeys.findById(keyId).orElse(null);
        if (key == null) {
            // a MISSING key keeps today's refusal order: the old role pre-filter refused a
            // VIEWER with 403 before anything loaded; everyone else got the service's 404
            if (!authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN)) {
                throw new org.springframework.security.access.AccessDeniedException("Access denied");
            }
            throw dev.pointsman.gateway.tenancy.AdminException.notFound("unknown key " + keyId);
        }
        authz.requireAtLeastLayered("admin.keys.lifecycle",
                key.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG, key.getOrgId(),
                Role.ADMIN,   // floor ADMIN either way - the ruled null-org degradation coincides
                authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN),
                authz.oldOrgVisibilityRule(key.getOrgId()), "unknown key " + keyId);
        identityAdmin.revokeKey(keyId);
    }

    /**
     * V34 — settles an UNCLASSIFIED key's kind, once. Same floor as the other key lifecycle
     * mutations (revoke, above), reused verbatim including the missing-key refusal order and the
     * null-org degradation: classification changes what a credential IS, which is lifecycle work.
     */
    @PutMapping("/keys/{keyId}/kind")
    public KeyResponse classifyKey(@PathVariable UUID keyId,
                                   @RequestBody(required = false) ClassifyKeyRequest request) {
        dev.pointsman.gateway.identity.ApiKey key = apiKeys.findById(keyId).orElse(null);
        if (key == null) {
            if (!authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN)) {
                throw new org.springframework.security.access.AccessDeniedException("Access denied");
            }
            throw dev.pointsman.gateway.tenancy.AdminException.notFound("unknown key " + keyId);
        }
        authz.requireAtLeastLayered("admin.keys.lifecycle",
                key.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG, key.getOrgId(),
                Role.ADMIN,
                authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN),
                authz.oldOrgVisibilityRule(key.getOrgId()), "unknown key " + keyId);
        ClassifyKeyRequest body = request == null ? new ClassifyKeyRequest(null, null) : request;
        dev.pointsman.gateway.identity.ApiKey classified =
                identityAdmin.classifyKey(keyId, body.declaredKind(), body.ownerAccountId());
        return KeyResponse.from(classified, limitReads.of("key", classified.getId()));
    }

    /**
     * Rotates a key: issues a new key with the old key's exact chain/limits/models/label and puts the
     * old key on a grace-window expiry (both work during the grace; then the old one dies). Returns the
     * new raw key ONCE — the standard issuance contract. Scoped like issuance: ADMIN, or a TENANT_ADMIN
     * rotating a key of their own org (the loaded key resolves its org, since the URL has no
     * org path variable to compare) — a foreign-org key 404s exactly like a nonexistent one, so
     * cross-tenant probing cannot confirm key existence.
     */
    @PostMapping("/keys/{keyId}/rotate")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedKeyResponse rotateKey(@PathVariable UUID keyId,
                                       @RequestBody(required = false) RotateKeyRequest request) {
        dev.pointsman.gateway.identity.ApiKey key = apiKeys.findById(keyId).orElse(null);
        if (key == null) {
            // a MISSING key keeps today's refusal order: the old role pre-filter refused a
            // VIEWER with 403 before anything loaded; everyone else got the service's 404
            if (!authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN)) {
                throw new org.springframework.security.access.AccessDeniedException("Access denied");
            }
            throw dev.pointsman.gateway.tenancy.AdminException.notFound("unknown key " + keyId);
        }
        authz.requireAtLeastLayered("admin.keys.lifecycle",
                key.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG, key.getOrgId(),
                Role.ADMIN,   // floor ADMIN either way - the ruled null-org degradation coincides
                authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN),
                authz.oldOrgVisibilityRule(key.getOrgId()), "unknown key " + keyId);
        RotateKeyRequest body = request == null ? RotateKeyRequest.empty() : request;
        long hours = body.graceHours() != null ? body.graceHours() : defaultRotationGraceHours;
        IdentityAdminService.IssuedKey issued = identityAdmin.rotateKey(keyId, Duration.ofHours(hours));
        return IssuedKeyResponse.from(issued.key(), limitReads.of("key", issued.key().getId()), issued.rawKey());
    }

    /**
     * Slice 2a — a key's limit overrides. Scoped like rotation: ADMIN or a TENANT_ADMIN of the key's own
     * org (the loaded key resolves its org since the URL has no org path variable) — a foreign-org key
     * 404s exactly like a missing one. The restrict-only clamp (child ≤ parent effective ceiling) is in
     * the service. A key carries no budget window (it comes from a parent), so that field is ignored.
     */
    @PutMapping("/keys/{keyId}/limits")
    public KeyResponse updateKeyLimits(@PathVariable UUID keyId, @RequestBody LimitsRequest request) {
        dev.pointsman.gateway.identity.ApiKey key = apiKeys.findById(keyId).orElse(null);
        if (key == null) {
            // a MISSING key keeps today's refusal order: the old role pre-filter refused a
            // VIEWER with 403 before anything loaded; everyone else got the service's 404
            if (!authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN)) {
                throw new org.springframework.security.access.AccessDeniedException("Access denied");
            }
            throw dev.pointsman.gateway.tenancy.AdminException.notFound("unknown key " + keyId);
        }
        authz.requireAtLeastLayered("admin.keys.lifecycle",
                key.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG, key.getOrgId(),
                Role.ADMIN,   // floor ADMIN either way - the ruled null-org degradation coincides
                authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN),
                authz.oldOrgVisibilityRule(key.getOrgId()), "unknown key " + keyId);
        return KeyResponse.from(identityAdmin.updateKeyLimits(keyId, request.toSpec()),
                limitReads.of("key", keyId));
    }

    /** A key's set + effective limits (resolved through its user? → app? → org → global chain). Visible = readable. */
    @GetMapping("/keys/{keyId}/effective-limits")
    public dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveKeyLimits(@PathVariable UUID keyId) {
        dev.pointsman.gateway.identity.ApiKey key = apiKeys.findById(keyId)
                .orElseThrow(() -> dev.pointsman.gateway.tenancy.AdminException.notFound("unknown key " + keyId));
        authz.requireAtLeastOrNotFound("admin.keys.read",
                key.getOrgId() == null ? TargetKind.ROOT : TargetKind.ORG, key.getOrgId(),
                key.getOrgId() == null ? Role.ADMIN : Role.VIEWER,   // the ruled null-org degradation
                authz.oldAnyRoleRule(dev.pointsman.gateway.tenancy.Role.ADMIN, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER)
                        && authz.oldOrgVisibilityRule(key.getOrgId()),
                "unknown key " + keyId);
        return identityAdmin.effectiveKeyLimits(keyId);
    }

    // ── Usage ─────────────────────────────────────────────────────────────────

    /**
     * Current calendar-month spend vs. budget for an organization.
     *
     * <p>Example: {@code GET /admin/usage?org=<uuid>}
     */
    @GetMapping("/usage")
    public IdentityAdminService.UsageSummary getUsage(@RequestParam UUID org) {
        authz.requireAtLeast("admin.usage", TargetKind.ORG, org, Role.VIEWER,
                authz.oldOwnOrgRule(org, dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,
                        dev.pointsman.gateway.tenancy.Role.VIEWER));
        return identityAdmin.usageSummary(org);
    }

    // ── Audit trail ────────────────────────────────────────────────────────────

    /**
     * The control-plane audit trail, newest first. Optional filters: {@code target} (a target id) and
     * {@code since} (ISO-8601 instant). Example: {@code GET /admin/audit?target=<uuid>&since=2026-07-01T00:00:00Z}.
     */
    @GetMapping("/audit")
    public List<AuditEventResponse> audit(@RequestParam(required = false) String target,
                                          @RequestParam(required = false)
                                          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant since,
                                          @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "50") int size) {
        authz.requireAtLeast("admin.audit", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        // EPOCH, not null: the repository's time bound is unconditional (see its javadoc -
        // the null-Instant bind 502'd this door's own default shape on Postgres).
        return audits.search(target,
                        since != null ? since : AdminAuditEventRepository.NO_LOWER_BOUND,
                        PageRequest.of(page, Math.min(size, 200)))
                .map(AuditEventResponse::from).getContent();
    }

    // ── User accounts ──────────────────────────────────────────────────────────
    // CORE-4 ruling: createUser assigns a role, which creates a grant, and granting is OWNER's
    // power in the design's role table - so the floor is OWNER, not ADMIN. updateUser reaches
    // the same floor by a different route: the enabled toggle suspends a principal, and until
    // the finer rule exists (a principal may not act on a principal stronger than themselves
    // at a shared scope - a recorded design gap), an ADMIN floor would let an ADMIN neutralise
    // an OWNER. Unobservable today (the only root grants are OWNER), load-bearing later.

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    public UserResponse createUser(@Valid @RequestBody CreateUserRequest request) {
        authz.requireAtLeast("admin.users", TargetKind.ROOT, null, Role.OWNER, authz.oldOperatorRule());
        return UserResponse.from(accounts.createUser(
                request.username(), request.password(), request.role(), request.orgId()));
    }

    @PostMapping("/organizations/{orgId}/keys/labels")
    public List<dev.pointsman.gateway.identity.ApiKeyRepository.LabelRow> keyLabels(@PathVariable UUID orgId, @RequestBody List<UUID> ids) {
        authz.requireAtLeast("admin.org.keys",TargetKind.ORG,orgId,Role.VIEWER,
                authz.oldOwnOrgRule(orgId,dev.pointsman.gateway.tenancy.Role.TENANT_ADMIN,dev.pointsman.gateway.tenancy.Role.VIEWER));
        if (ids == null || ids.size()>1000 || ids.stream().anyMatch(java.util.Objects::isNull)) throw dev.pointsman.gateway.tenancy.AdminException.badRequest("Provide at most 1000 non-null key IDs");
        return ids.isEmpty()?List.of():apiKeys.labels(orgId,ids);
    }

    @GetMapping("/users")
    public List<UserResponse> listUsers() {
        authz.requireAtLeast("admin.users", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return accounts.listUsers().stream().map(UserResponse::from).toList();
    }

    @GetMapping("/users/page")
    public PageResponse<UserResponse> pageUsers(@RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size, @RequestParam(defaultValue = "") String search) {
        authz.requireAtLeast("admin.users", TargetKind.ROOT, null, Role.ADMIN, authz.oldOperatorRule());
        return PageResponse.of(accounts.pageUsers(page, size, search), UserResponse::from);
    }

    @PatchMapping("/users/{userId}")
    public UserResponse updateUser(@PathVariable UUID userId, @RequestBody UpdateUserRequest request) {
        authz.requireAtLeast("admin.users", TargetKind.ROOT, null, Role.OWNER, authz.oldOperatorRule());
        return UserResponse.from(accounts.updateUser(userId, request.enabled(), request.password()));
    }
}
