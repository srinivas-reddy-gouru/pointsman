package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.tenancy.Role;
import jakarta.validation.constraints.NotBlank;

import java.util.UUID;

/**
 * Body for {@code POST /admin/users}.
 *
 * <ul>
 *   <li>{@code role} is optional; defaults to {@code ADMIN} in {@link dev.pointsman.gateway.tenancy.AdminService}.</li>
 *   <li>{@code orgId} is required for {@code TENANT_ADMIN} and {@code VIEWER} roles;
 *       ignored (and should be {@code null}) for global {@code ADMIN} accounts.</li>
 * </ul>
 */
public record CreateUserRequest(
        @NotBlank(message = "username must not be blank")
        String username,

        @NotBlank(message = "password must not be blank")
        String password,

        Role role,

        @JsonProperty("org_id")
        UUID orgId
) {
}
