package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Body for {@code POST /admin/keys/{keyId}/rotate}. Optional — an empty body rotates with the
 * configured default grace ({@code pointsman.auth.rotation.default-grace-hours}, 24h).
 */
public record RotateKeyRequest(
        @JsonProperty("grace_hours") Long graceHours
) {
    public static RotateKeyRequest empty() {
        return new RotateKeyRequest(null);
    }
}
