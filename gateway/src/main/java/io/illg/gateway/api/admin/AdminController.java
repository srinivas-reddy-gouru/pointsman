package io.illg.gateway.api.admin;

import io.illg.gateway.tenancy.AdminService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The control-plane REST API, mounted at {@code /admin/**} and gated by an authenticated
 * {@code ROLE_ADMIN} account (HTTP Basic — see {@code SecurityConfig}). It is a thin, validating
 * facade over {@link AdminService}, which owns the transactions and invariants.
 *
 * <h2>Endpoints</h2>
 * <ul>
 *   <li>{@code POST   /admin/tenants}                  — create a tenant</li>
 *   <li>{@code GET    /admin/tenants}                  — list tenants</li>
 *   <li>{@code POST   /admin/tenants/{id}/keys}        — issue a virtual key (raw key returned once)</li>
 *   <li>{@code GET    /admin/tenants/{id}/keys}        — list a tenant's keys (prefix only)</li>
 *   <li>{@code DELETE /admin/keys/{id}}                — revoke a key</li>
 *   <li>{@code POST   /admin/users}                    — create an admin account</li>
 *   <li>{@code GET    /admin/users}                    — list admin accounts</li>
 *   <li>{@code PATCH  /admin/users/{id}}               — enable/disable or reset password</li>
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
    public TenantResponse createTenant(@Valid @RequestBody CreateTenantRequest request) {
        return TenantResponse.from(admin.createTenant(request.name(), request.monthlyBudgetUsd()));
    }

    @GetMapping("/tenants")
    public List<TenantResponse> listTenants() {
        return admin.listTenants().stream().map(TenantResponse::from).toList();
    }

    // ── Virtual keys ──────────────────────────────────────────────────────────────

    @PostMapping("/tenants/{tenantId}/keys")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedKeyResponse issueKey(@PathVariable UUID tenantId,
                                      @RequestBody(required = false) IssueKeyRequest request) {
        IssueKeyRequest body = request == null ? IssueKeyRequest.empty() : request;
        AdminService.IssuedKey issued = admin.issueKey(tenantId, body.toSpec());
        return IssuedKeyResponse.from(issued.key(), issued.rawKey());
    }

    @GetMapping("/tenants/{tenantId}/keys")
    public List<KeyResponse> listKeys(@PathVariable UUID tenantId) {
        return admin.listKeys(tenantId).stream().map(KeyResponse::from).toList();
    }

    @DeleteMapping("/keys/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeKey(@PathVariable UUID keyId) {
        admin.revokeKey(keyId);
    }

    // ── Admin accounts ──────────────────────────────────────────────────────────

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    public UserResponse createUser(@Valid @RequestBody CreateUserRequest request) {
        return UserResponse.from(admin.createUser(request.username(), request.password(), request.role()));
    }

    @GetMapping("/users")
    public List<UserResponse> listUsers() {
        return admin.listUsers().stream().map(UserResponse::from).toList();
    }

    @PatchMapping("/users/{userId}")
    public UserResponse updateUser(@PathVariable UUID userId, @RequestBody UpdateUserRequest request) {
        return UserResponse.from(admin.updateUser(userId, request.enabled(), request.password()));
    }
}
