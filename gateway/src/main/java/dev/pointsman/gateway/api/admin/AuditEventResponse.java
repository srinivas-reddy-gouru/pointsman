package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.tenancy.AdminAuditEvent;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** One control-plane audit row, as returned by {@code GET /admin/audit}. */
public record AuditEventResponse(
        UUID id,
        @JsonProperty("occurred_at") Instant occurredAt,
        String actor,
        String action,
        @JsonProperty("target_type") String targetType,
        @JsonProperty("target_id") String targetId,
        Map<String, Object> detail
) {
    public static AuditEventResponse from(AdminAuditEvent e) {
        return new AuditEventResponse(e.getId(), e.getOccurredAt(), e.getActor(), e.getAction(),
                e.getTargetType(), e.getTargetId(), e.getDetail());
    }
}
