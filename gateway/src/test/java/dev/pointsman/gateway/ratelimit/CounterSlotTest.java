package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.DefaultKeyCeiling;
import dev.pointsman.gateway.core.limit.PlatformCeiling;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import dev.pointsman.gateway.core.store.Derivation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE TAG POLICY, PINNED. The whole cluster route rests on one decision made per counter, and
 * every way of getting it wrong is quiet: a supra-tenant counter tagged by the requesting tenant
 * splits a ceiling into one ceiling per tenant, and a tenant counter tagged by anything that
 * varies between requests splits it into a counter per request shape. Neither raises an error.
 */
class CounterSlotTest {

    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID TEAM = UUID.randomUUID();
    private static final UUID KEY_SCOPE = UUID.randomUUID();

    private static ScopePath path(UUID... targetToTenant) {
        List<ScopeRef> refs = new java.util.ArrayList<>();
        for (UUID id : targetToTenant) {
            refs.add(new ScopeRef(id, ScopeRef.Kind.GROUP));
        }
        refs.add(new ScopeRef(TENANT, ScopeRef.Kind.TENANT));
        refs.add(new ScopeRef(Derivation.rootScopeId(), ScopeRef.Kind.PLATFORM));
        return new ScopePath(refs);
    }

    @Test
    @DisplayName("M-SUPRA-TENANT-SET: exactly the three scopes above the tenant wall are supra-tenant")
    void theThreeSupraTenantScopes() {
        assertThat(CounterSlot.isSupraTenant(Derivation.rootScopeId())).isTrue();
        assertThat(CounterSlot.isSupraTenant(PlatformCeiling.PLATFORM_SCOPE)).isTrue();
        assertThat(CounterSlot.isSupraTenant(DefaultKeyCeiling.DEFAULT_KEY_SCOPE)).isTrue();

        // Everything inside the tree is not - a tenant, a team, a key scope, anything authored.
        assertThat(CounterSlot.isSupraTenant(TENANT)).isFalse();
        assertThat(CounterSlot.isSupraTenant(TEAM)).isFalse();
        assertThat(CounterSlot.isSupraTenant(UUID.randomUUID())).isFalse();
    }

    @Test
    @DisplayName("A rule anywhere below the wall tags by the tenant, whatever depth it sits at")
    void tenantScopedRulesTagByTenant() {
        UUID node = CounterSlot.tenantTagNode(path(KEY_SCOPE, TEAM));
        assertThat(node).isEqualTo(TENANT);

        // A key-scoped rule, a team-scoped rule and the tenant's own rule all land on ONE tag -
        // which is the whole point: one reserve call, one slot.
        assertThat(CounterSlot.tagFor(KEY_SCOPE, node)).isEqualTo(TENANT.toString());
        assertThat(CounterSlot.tagFor(TEAM, node)).isEqualTo(TENANT.toString());
        assertThat(CounterSlot.tagFor(TENANT, node)).isEqualTo(TENANT.toString());
    }

    @Test
    @DisplayName("M-CEILING-NOT-PER-TENANT: a supra-tenant rule NEVER takes the requesting tenant's tag")
    void supraTenantRulesKeepOneCounter() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();

        // The defect this whole design exists to prevent: were these to differ, a global ceiling
        // of 50 rpm would become 50 rpm PER TENANT, and nothing would say so.
        for (UUID supra : List.of(Derivation.rootScopeId(),
                PlatformCeiling.PLATFORM_SCOPE, DefaultKeyCeiling.DEFAULT_KEY_SCOPE)) {
            assertThat(CounterSlot.tagFor(supra, tenantA))
                    .isEqualTo(CounterSlot.tagFor(supra, tenantB))
                    .isEqualTo(CounterSlot.PLATFORM_TAG);
        }
    }

    @Test
    @DisplayName("The node below the root is the tenant's generalization, not the path's target")
    void tagNodeIsTheNodeBelowTheRoot() {
        // Two sibling groups under the same tenant resolve the SAME tag. Tagging by the target
        // would give them different ones and split every counter they share one level up.
        assertThat(CounterSlot.tenantTagNode(path(KEY_SCOPE, TEAM)))
                .isEqualTo(CounterSlot.tenantTagNode(path(UUID.randomUUID(), TEAM)));

        // A tenant-less path still has a node below the root, and it is that node.
        UUID group = UUID.randomUUID();
        ScopePath noTenant = new ScopePath(List.of(
                new ScopeRef(group, ScopeRef.Kind.GROUP),
                new ScopeRef(Derivation.rootScopeId(), ScopeRef.Kind.PLATFORM)));
        assertThat(CounterSlot.tenantTagNode(noTenant)).isEqualTo(group);

        // The bare root path has no node below the root at all.
        ScopePath rootOnly = new ScopePath(List.of(
                new ScopeRef(Derivation.rootScopeId(), ScopeRef.Kind.PLATFORM)));
        assertThat(CounterSlot.tenantTagNode(rootOnly)).isNull();
        assertThat(CounterSlot.tagFor(TEAM, null)).isEqualTo(CounterSlot.PLATFORM_TAG);
    }

    @Test
    @DisplayName("The tag is the FIRST brace group in the key, which is where Redis reads the slot")
    void theTagLeadsTheKey() {
        String key = CounterSlot.tagged("abc", "limitrule:" + KEY_SCOPE + ":-:-");
        assertThat(key).startsWith("{abc}:");
        assertThat(key.indexOf('{')).isZero();

        // Anything the key carries after the tag is free to vary without moving the slot - the
        // property that lets one rule keep a calendar bucket per period on one slot.
        assertThat(CounterSlot.tagged("abc", "x").substring(0, 6))
                .isEqualTo(CounterSlot.tagged("abc", "y").substring(0, 6));
    }
}
