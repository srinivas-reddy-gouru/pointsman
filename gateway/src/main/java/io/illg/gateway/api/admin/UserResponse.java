package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.tenancy.Role;
import io.illg.gateway.tenancy.User;

import java.time.Instant;
import java.util.UUID;

/** Control-plane account view. Never includes the password hash. */
public record UserResponse(
        UUID id,
        String username,
        Role role,
        @JsonProperty("tenant_id") UUID tenantId,
        boolean enabled,
        @JsonProperty("created_at") Instant createdAt
) {
    public static UserResponse from(User user) {
        return new UserResponse(user.getId(), user.getUsername(), user.getRole(),
                user.getTenantId(), user.isEnabled(), user.getCreatedAt());
    }
}
