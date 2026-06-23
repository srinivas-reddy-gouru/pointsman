package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.tenancy.AdminUser;
import io.illg.gateway.tenancy.Role;

import java.time.Instant;
import java.util.UUID;

/** Admin-account view. Never includes the password hash. */
public record UserResponse(
        UUID id,
        String username,
        Role role,
        boolean enabled,
        @JsonProperty("created_at") Instant createdAt
) {
    public static UserResponse from(AdminUser user) {
        return new UserResponse(user.getId(), user.getUsername(), user.getRole(),
                user.isEnabled(), user.getCreatedAt());
    }
}
