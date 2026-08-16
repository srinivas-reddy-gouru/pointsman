package dev.pointsman.gateway.core.scope;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CORE-1a: a malformed path is rejected AT CONSTRUCTION, never allowed to produce a silently
 * wrong answer inside the decision. The valid shapes are the design's (Part 1): the platform
 * root alone, tenant under platform, groups under tenant.
 */
class ScopePathTest {

    private static final ScopeRef PLATFORM = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.PLATFORM);
    private static final ScopeRef TENANT = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.TENANT);
    private static final ScopeRef GROUP = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.GROUP);
    private static final ScopeRef PROJECT = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.GROUP);

    @Test
    @DisplayName("the valid shapes construct: root alone, tenant under root, groups under tenant")
    void validShapesConstruct() {
        assertThat(new ScopePath(List.of(PLATFORM)).tenantId()).isNull();
        assertThat(new ScopePath(List.of(TENANT, PLATFORM)).tenantId()).isEqualTo(TENANT.id());
        ScopePath deep = new ScopePath(List.of(PROJECT, GROUP, TENANT, PLATFORM));
        assertThat(deep.tenantId()).isEqualTo(TENANT.id());
        assertThat(deep.target()).isEqualTo(PROJECT);
        assertThat(deep.root()).isEqualTo(PLATFORM);
        assertThat(deep.contains(GROUP.id())).isTrue();
        assertThat(deep.contains(UUID.randomUUID())).isFalse();
    }

    @Test
    @DisplayName("a path that does not end at the platform root is malformed")
    void mustEndAtPlatformRoot() {
        assertThatThrownBy(() -> new ScopePath(List.of(GROUP, TENANT)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("platform root");
        assertThatThrownBy(() -> new ScopePath(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("PLATFORM may not appear anywhere except the root")
    void platformOnlyAtRoot() {
        assertThatThrownBy(() -> new ScopePath(List.of(PLATFORM, TENANT, PLATFORM)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("root of a path");
    }

    @Test
    @DisplayName("at most one TENANT, and it sits directly below the root - the hard wall has one place")
    void tenantShapeEnforced() {
        ScopeRef otherTenant = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.TENANT);
        assertThatThrownBy(() -> new ScopePath(List.of(otherTenant, TENANT, PLATFORM)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScopePath(List.of(TENANT, GROUP, PLATFORM)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("directly below");
    }
}
