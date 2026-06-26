package io.illg.gateway.api.admin;

import io.illg.gateway.tenancy.AdminService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;
import java.util.UUID;

/**
 * The control-plane REST API, mounted at {@code /admin/**} and gated by an authenticated
 * control-plane account (HTTP Basic — see {@code SecurityConfig}). Per-endpoint
 * {@code @PreAuthorize} enforces the role + tenant-scope rules:
 *
 * <ul>
 *   <li>{@code ADMIN} — global; can call any endpoint.</li>
 *   <li>{@code TENANT_ADMIN} — can issue/list keys and manage users only for their own tenant
 *       (enforced by comparing {@code authentication.principal.tenantId} with the path variable).
 *       Global operations (list all tenants, create tenants, revoke arbitrary keys) are
 *       ADMIN-only.</li>
 *   <li>{@code VIEWER} — read-only: {@code GET} endpoints for their own tenant.</li>
 * </ul>
 *
 * <h2>Endpoints</h2>
 * <ul>
 *   <li>{@code POST   /admin/tenants}                  — create a tenant (ADMIN)</li>
 *   <li>{@code GET    /admin/tenants}                  — list all tenants (ADMIN)</li>
 *   <li>{@code POST   /admin/tenants/{id}/keys}        — issue a virtual key (ADMIN or own TENANT_ADMIN)</li>
 *   <li>{@code GET    /admin/tenants/{id}/keys}        — list a tenant's keys (ADMIN or own TENANT_ADMIN/VIEWER)</li>
 *   <li>{@code DELETE /admin/keys/{id}}                — revoke a key (ADMIN)</li>
 *   <li>{@code POST   /admin/users}                    — create a user account (ADMIN)</li>
 *   <li>{@code GET    /admin/users}                    — list all user accounts (ADMIN)</li>
 *   <li>{@code PATCH  /admin/users/{id}}               — enable/disable or reset password (ADMIN)</li>
 * </ul>
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final AdminService admin;

    public AdminController(AdminService admin) {
        this.admin = admin;
    }

    // ── Tenants ─────────────────────────────────────────────────────────────────

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    public TenantResponse createTenant(@Valid @RequestBody CreateTenantRequest request) {
        return TenantResponse.from(admin.createTenant(request.name(), request.monthlyBudgetUsd()));
    }

    @GetMapping("/tenants")
    @PreAuthorize("hasRole('ADMIN')")
    public List<TenantResponse> listTenants() {
        return admin.listTenants().stream().map(TenantResponse::from).toList();
    }

    // ── Virtual keys ──────────────────────────────────────────────────────────────

    @PostMapping("/tenants/{tenantId}/keys")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN') or "
            + "(hasRole('TENANT_ADMIN') and authentication.principal.tenantId == #tenantId)")
    public IssuedKeyResponse issueKey(@PathVariable UUID tenantId,
                                      @RequestBody(required = false) IssueKeyRequest request) {
        IssueKeyRequest body = request == null ? IssueKeyRequest.empty() : request;
        AdminService.IssuedKey issued = admin.issueKey(tenantId, body.toSpec());
        return IssuedKeyResponse.from(issued.key(), issued.rawKey());
    }

    @GetMapping("/tenants/{tenantId}/keys")
    @PreAuthorize("hasRole('ADMIN') or "
            + "((hasRole('TENANT_ADMIN') or hasRole('VIEWER')) and authentication.principal.tenantId == #tenantId)")
    public List<KeyResponse> listKeys(@PathVariable UUID tenantId) {
        return admin.listKeys(tenantId).stream().map(KeyResponse::from).toList();
    }

    @DeleteMapping("/keys/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasRole('ADMIN')")
    public void revokeKey(@PathVariable UUID keyId) {
        admin.revokeKey(keyId);
    }

    // ── Usage ─────────────────────────────────────────────────────────────────

    /**
     * Current-month spend vs. budget for a tenant.
     *
     * <p>Example: {@code GET /admin/usage?tenant=<uuid>}
     */
    @GetMapping("/usage")
    @PreAuthorize("hasRole('ADMIN') or "
            + "((hasRole('TENANT_ADMIN') or hasRole('VIEWER')) and authentication.principal.tenantId == #tenantId)")
    public AdminService.UsageSummary getUsage(@RequestParam UUID tenant) {
        return admin.usageSummary(tenant);
    }

    // ── User accounts ──────────────────────────────────────────────────────────

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    public UserResponse createUser(@Valid @RequestBody CreateUserRequest request) {
        return UserResponse.from(admin.createUser(
                request.username(), request.password(), request.role(), request.tenantId()));
    }

    @GetMapping("/users")
    @PreAuthorize("hasRole('ADMIN')")
    public List<UserResponse> listUsers() {
        return admin.listUsers().stream().map(UserResponse::from).toList();
    }

    @PatchMapping("/users/{userId}")
    @PreAuthorize("hasRole('ADMIN')")
    public UserResponse updateUser(@PathVariable UUID userId, @RequestBody UpdateUserRequest request) {
        return UserResponse.from(admin.updateUser(userId, request.enabled(), request.password()));
    }
}
