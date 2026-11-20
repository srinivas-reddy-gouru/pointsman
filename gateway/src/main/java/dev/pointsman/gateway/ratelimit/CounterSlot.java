package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.DefaultKeyCeiling;
import dev.pointsman.gateway.core.limit.PlatformCeiling;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import dev.pointsman.gateway.core.store.Derivation;

import java.util.List;
import java.util.UUID;

/**
 * WHICH SLOT A RULE COUNTER LIVES ON - the hash tag, decided in ONE place.
 *
 * <p>A multi-key EVAL under Redis Cluster requires every key in one hash slot. The limits engine
 * reserves every counter a request touches in one such call, so the whole question is whether
 * that key SET can be made to share a slot without changing what any counter means.
 *
 * <h2>The tag is decided by the RULE's scope, never by the request's</h2>
 * This is the load-bearing sentence, and the first attempt at this got it wrong. Tagging by the
 * requesting tenant co-locates beautifully and silently destroys any counter that is SHARED
 * across tenants: a global ceiling of 50 rpm becomes 50 rpm per tenant, which is not a ceiling.
 * So the tag asks a question about the COUNTER, not about the caller - is this counter shared
 * above the tenant wall? - and only counters that are not shared take a tenant tag.
 *
 * <h2>Exactly three scopes sit above the tenant wall, and all three are constants</h2>
 * {@link ScopePath} rejects at construction any path with more than one TENANT or with a TENANT
 * anywhere but directly below the root. So the root is the ONLY supra-tenant node in the tree,
 * and the two synthesized rule families ({@link PlatformCeiling}, {@link DefaultKeyCeiling})
 * count by fixed identities of their own. That makes "is this counter shared across tenants?" a
 * comparison against three compile-time UUIDs rather than a tree walk - cheap enough to run on
 * every counter of every request.
 *
 * <h2>Why the node below the root, rather than the tenant</h2>
 * A path is platform / tenant / groups, but the TENANT is optional - a group may sit directly
 * under the root with no tenant above it. Tagging by {@code tenantId()} would hand those paths a
 * null. The node DIRECTLY BELOW THE ROOT is the exact generalization: it IS the tenant whenever
 * one exists, and it is the structurally equivalent node when one does not. Tagging by the
 * path's TARGET instead would fragment - two sibling groups under a shared parent would tag that
 * parent's counter differently and split it in two, which is the same defect one level down.
 */
public final class CounterSlot {

    /**
     * The fixed tag every supra-tenant counter shares. Fixed BECAUSE it is shared: these counters
     * are one counter for the whole deployment, so they belong on one slot, and a fixed tag puts
     * them there. The synthesized families are few - at most three ceilings plus the anonymous
     * consumer's three - so for them the hot-slot worry that forbids low-cardinality tags
     * elsewhere does not apply: that is not a partition of traffic, it is a handful of singletons.
     *
     * <p><b>The one shape that can make this slot hot is an operator rule at the platform root
     * whose count_by is high-cardinality</b> - "100 rpm per credential, deployment-wide" is one
     * counter per credential, and all of them land here. That is CORRECT (the counter is shared
     * across tenants, so it cannot take a tenant tag and stay whole) and it is a real
     * concentration. It is documented rather than refused, because refusing it would remove a
     * working capability to prevent a performance shape, and the measured floor for a single slot
     * is around 10,800 reserves per second. An operator who needs more than that from one rule
     * should attach it per tenant instead.
     */
    public static final String PLATFORM_TAG = "platform";

    private CounterSlot() {
    }

    /**
     * Is a rule at this scope counted by traffic from more than one tenant? True for the platform
     * root and for the two synthesized families. A rule anywhere else is inside exactly one
     * tenant's subtree by the path invariant, so its counter is that tenant's alone.
     */
    public static boolean isSupraTenant(UUID ruleScopeId) {
        return Derivation.rootScopeId().equals(ruleScopeId)
                || PlatformCeiling.PLATFORM_SCOPE.equals(ruleScopeId)
                || DefaultKeyCeiling.DEFAULT_KEY_SCOPE.equals(ruleScopeId);
    }

    /**
     * The node directly below the platform root - the tenant when the path has one, and the
     * structurally equivalent node when it does not. Null only for the root path itself, which
     * carries no rules a tenant could own.
     */
    public static UUID tenantTagNode(ScopePath path) {
        List<ScopeRef> refs = path.fromTargetToRoot();
        return refs.size() < 2 ? null : refs.get(refs.size() - 2).id();
    }

    /**
     * The hash tag for one counter: the fixed platform tag when the rule is supra-tenant, the
     * path's tenant-level node otherwise. A null node (the bare root path) falls back to the
     * platform tag rather than inventing one - there is no tenant to name, and the counter is
     * deployment-wide by construction.
     */
    public static String tagFor(UUID ruleScopeId, UUID tenantTagNode) {
        if (isSupraTenant(ruleScopeId) || tenantTagNode == null) {
            return PLATFORM_TAG;
        }
        return tenantTagNode.toString();
    }

    /**
     * The key with its tag in front. The tag goes FIRST because Redis reads the slot from the
     * first {@code {...}} in the key, so anything preceding it is decoration and anything after
     * it is free to vary - which is what lets one rule keep several keys (a sliding window's two,
     * a calendar bucket per period) on one slot.
     */
    public static String tagged(String tag, String key) {
        return "{" + tag + "}:" + key;
    }
}
