package dev.pointsman.gateway.api.admin;

/**
 * Body for {@code PATCH /admin/users/{userId}}. Both fields optional: send {@code enabled} to
 * activate/deactivate an account, {@code password} to reset its password, or both.
 */
public record UpdateUserRequest(
        Boolean enabled,
        String password
) {
}
