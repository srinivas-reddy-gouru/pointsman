package io.illg.gateway.api.admin;

import io.illg.gateway.tenancy.Role;
import jakarta.validation.constraints.NotBlank;

/** Body for {@code POST /admin/users}. {@code role} is optional and defaults to {@code ADMIN}. */
public record CreateUserRequest(
        @NotBlank(message = "username must not be blank")
        String username,

        @NotBlank(message = "password must not be blank")
        String password,

        Role role
) {
}
