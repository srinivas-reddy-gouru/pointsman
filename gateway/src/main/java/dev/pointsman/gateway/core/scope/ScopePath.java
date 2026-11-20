package dev.pointsman.gateway.core.scope;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The ordered ancestor walk from a target scope up to the platform root (design.md Part 1.4) -
 * what the authorization decision walks. Carries the operations the decision needs and no
 * others: does the path contain a scope, what tenant does it belong to.
 *
 * <p>Malformed paths are rejected AT CONSTRUCTION rather than producing a silently wrong
 * answer later: the path must be non-empty, must end at the platform root, may contain
 * PLATFORM nowhere else, and may contain at most one TENANT, which (when present) sits
 * directly below the root - the design's shape, platform / tenant / groups.
 *
 * <p>The tenant is DERIVED from the path's single TENANT node rather than carried as a second
 * field, so the path and its tenant cannot disagree.
 */
public record ScopePath(List<ScopeRef> fromTargetToRoot) {

    public ScopePath {
        Objects.requireNonNull(fromTargetToRoot, "fromTargetToRoot");
        fromTargetToRoot = List.copyOf(fromTargetToRoot);
        if (fromTargetToRoot.isEmpty()) {
            throw new IllegalArgumentException("a scope path cannot be empty");
        }
        int last = fromTargetToRoot.size() - 1;
        if (fromTargetToRoot.get(last).kind() != ScopeRef.Kind.PLATFORM) {
            throw new IllegalArgumentException(
                    "a scope path must end at the platform root, got " + fromTargetToRoot.get(last).kind());
        }
        int tenants = 0;
        for (int i = 0; i < fromTargetToRoot.size(); i++) {
            ScopeRef ref = fromTargetToRoot.get(i);
            if (i < last && ref.kind() == ScopeRef.Kind.PLATFORM) {
                throw new IllegalArgumentException("PLATFORM may only appear at the root of a path");
            }
            if (ref.kind() == ScopeRef.Kind.TENANT) {
                tenants++;
                if (i != last - 1) {
                    throw new IllegalArgumentException(
                            "a TENANT must sit directly below the platform root");
                }
            }
        }
        if (tenants > 1) {
            throw new IllegalArgumentException("a scope path may cross at most one TENANT");
        }
    }

    /** Is the given scope one of the nodes on this path? */
    public boolean contains(UUID scopeId) {
        for (ScopeRef ref : fromTargetToRoot) {
            if (ref.id().equals(scopeId)) {
                return true;
            }
        }
        return false;
    }

    /** The tenant this path belongs to, or null for the platform root itself. */
    public UUID tenantId() {
        for (ScopeRef ref : fromTargetToRoot) {
            if (ref.kind() == ScopeRef.Kind.TENANT) {
                return ref.id();
            }
        }
        return null;
    }

    /** The scope the request targets - the first element of the walk. */
    public ScopeRef target() {
        return fromTargetToRoot.get(0);
    }

    /** The platform root - the last element of the walk. */
    public ScopeRef root() {
        return fromTargetToRoot.get(fromTargetToRoot.size() - 1);
    }
}
