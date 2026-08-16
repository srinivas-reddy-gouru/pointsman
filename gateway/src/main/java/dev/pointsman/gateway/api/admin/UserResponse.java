package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.Role;

import java.time.Instant;
import java.util.UUID;

/** Control-plane account view. Never includes the password hash. */
public record UserResponse(
        UUID id,
        String username,
        Role role,
        @JsonProperty("org_id") UUID orgId,
        boolean enabled,
        @JsonProperty("created_at") Instant createdAt
) {
    public static UserResponse from(AdminAccount user) {
        return new UserResponse(user.getId(), user.getUsername(), user.getRole(),
                user.getOrgId(), user.isEnabled(), user.getCreatedAt());
    }
}
