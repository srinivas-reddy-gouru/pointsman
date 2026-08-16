package dev.pointsman.gateway.core.scope;

import java.util.Objects;
import java.util.UUID;

/**
 * One node of the scope tree, as the decision sees it (design.md Part 1): an identifier plus
 * the kind. Kind matters to the decision because the tenant boundary check depends on it -
 * PLATFORM marks the one root above all tenants, TENANT marks the hard isolation wall.
 */
public record ScopeRef(UUID id, Kind kind) {

    public enum Kind { PLATFORM, TENANT, GROUP }

    public ScopeRef {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
    }
}
