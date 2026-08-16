package dev.pointsman.gateway.api.admin;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/**
 * Slice 1b — body for {@code POST /admin/apps/{appId}/users}: create a limit-bearing hierarchy user.
 *
 * <p>DELIBERATELY DISTINCT from {@link CreateUserRequest}, which creates an {@code admin_accounts}
 * console login (username / password / role / orgId). Conflating them would break admin-account
 * management — this record carries only {@code email}. Per-user limits are Slice 2 (view-only now).
 */
public record CreateHierarchyUserRequest(@NotBlank @Email String email) { }
