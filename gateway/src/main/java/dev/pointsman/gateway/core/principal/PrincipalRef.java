package dev.pointsman.gateway.core.principal;

import java.util.Objects;
import java.util.UUID;

/**
 * A principal as the decision sees it (design.md Part 2): anything that can be granted a role
 * or held responsible for an action. The tenant is nullable for platform staff, who belong to
 * no tenant and reach across the wall only through a grant at the platform root.
 */
public record PrincipalRef(UUID id, Kind kind, Status status, UUID tenantId) {

    public enum Kind { HUMAN, SERVICE }

    public enum Status { ACTIVE, SUSPENDED, DELETED }

    public PrincipalRef {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(status, "status");
        // tenantId is deliberately nullable: platform staff belong to no tenant
    }
}
