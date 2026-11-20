package dev.pointsman.gateway.core.authz;

import dev.pointsman.gateway.core.grant.Grant;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.principal.PrincipalRef;
import dev.pointsman.gateway.core.scope.ScopePath;

import java.time.Instant;
import java.util.Collection;
import java.util.Objects;
import java.util.Optional;

/**
 * The authorization decision (design.md Part 5.3): one pure function, called by every
 * endpoint, containing no endpoint-specific role lists. Everything it needs arrives in the
 * signature - grants, path, required role, and the instant to evaluate against. No
 * repository, no service, no context, and TIME IS A PARAMETER, never a read: this project
 * has been bitten three times by ambient time in tests, and the injected instant is the seam
 * that prevents the fourth.
 *
 * <p>The rules, in order (each is a named pin in AuthzDecisionTest):
 * <ol>
 *   <li>A principal whose status is not ACTIVE is denied, whatever grants they hold.</li>
 *   <li>No grant anywhere on the path means denied. Empty means deny, never allow.</li>
 *   <li>The effective role is the STRONGEST role among grants whose scope lies on the path
 *       (grants only add; a weaker grant lower down never subtracts).</li>
 *   <li>Expired grants are not considered.</li>
 *   <li>A target in a different tenant is denied unless the principal holds a grant at the
 *       platform root. This holds even against corrupted grant data - a grant that somehow
 *       sits on another tenant's path confers nothing across the wall (defense in depth;
 *       by construction no such grant should exist).</li>
 *   <li>The decision is whether the effective role is at least the required role.</li>
 * </ol>
 */
public final class Authz {

    private Authz() {
    }

    /** May this principal perform an action requiring {@code required} at the target scope? */
    public static boolean allow(PrincipalRef principal, Collection<Grant> grants,
                                ScopePath path, Role required, Instant at) {
        if (principal.status() != PrincipalRef.Status.ACTIVE) {
            return false;                                            // rule 1
        }
        boolean crossTenant = !Objects.equals(path.tenantId(), principal.tenantId());
        if (crossTenant && !holdsPlatformGrant(principal, grants, path, at)) {
            return false;                                            // rule 5
        }
        return effectiveRole(principal, grants, path, at)
                .map(effective -> effective.atLeast(required))       // rule 6
                .orElse(false);                                      // rule 2
    }

    /**
     * The strongest role among the principal's alive grants whose scope lies on the path
     * (rules 3 and 4), or empty when none. Grants belonging to a different principal confer
     * nothing, whatever collection the caller hands in.
     */
    public static Optional<Role> effectiveRole(PrincipalRef principal, Collection<Grant> grants,
                                               ScopePath path, Instant at) {
        Role strongest = null;
        for (Grant grant : grants) {
            if (!grant.principalId().equals(principal.id())) {
                continue;
            }
            if (!grant.aliveAt(at)) {
                continue;                                            // rule 4
            }
            if (!path.contains(grant.scopeId())) {
                continue;
            }
            strongest = strongest == null ? grant.role() : Role.strongest(strongest, grant.role());
        }
        return Optional.ofNullable(strongest);
    }

    /**
     * The delegation check (design.md Part 5.5), also pure: an actor may grant only a role
     * less than or equal to the strongest they hold at that scope, and only at a scope on
     * their own path. Both clauses fall out of one computation: the actor's strongest alive
     * grant ON THE TARGET PATH must be at least the role being granted - off the path, they
     * hold nothing there, and nothing grants nothing. Without this an ADMIN promotes
     * themselves to OWNER and the ladder is decorative.
     *
     * <p>Like {@link #effectiveRole}, this function does not trust the collection it is
     * handed: grants belonging to a different principal confer nothing, so a call site that
     * passes a wider collection than the actor's own - the loaded-for-authorization set, the
     * grants visible at a scope - cannot let an actor delegate with somebody else's
     * authority. That is the shape of the published escalation in a comparable gateway, and
     * it is refused here rather than in a Javadoc sentence. A non-ACTIVE actor may delegate
     * nothing, for the same reason: self-sufficiency in this function costs one line, and a
     * division of labour that lives in prose does not fail a build.
     */
    public static boolean mayGrant(PrincipalRef actor, Collection<Grant> grants,
                                   ScopePath targetPath, Role roleToGrant, Instant at) {
        Role strongest = strongestOnPath(actor, grants, targetPath, at);
        if (strongest == null) {
            return false;
        }
        // Review finding 8.20, RULED: handing out access is delegation-shaped, like handing out
        // structure (createScope requires OWNER at the parent), so a grant sits STRICTLY below the
        // grantor's strongest role - a VIEWER does not hand out VIEWER, an ADMIN does not mint
        // ADMINs. The one exception is the top of the ladder: an OWNER may grant OWNER, because
        // nothing is above OWNER and a literal strictly-below rule would make ownership
        // undelegable through the door. The old rule was "at or below" and the code did exactly
        // what its message said; the ruling changed the rule.
        return strongest.strictlyAbove(roleToGrant) || strongest == Role.OWNER;
    }

    /**
     * Revocation is delegation's mirror with one allowance (8.20): removing access takes the same
     * standing as granting it, EXCEPT that an actor may always revoke a grant they created
     * themselves - a VIEWER who once handed out VIEWER may take it back, even though granting it is
     * no longer theirs to do. {@code grantedBy} is the grant row's author; null means unknown, and
     * unknown earns no allowance.
     */
    public static boolean mayRevoke(PrincipalRef actor, Collection<Grant> grants,
                                    ScopePath targetPath, Role roleToRevoke, java.util.UUID grantedBy,
                                    Instant at) {
        if (mayGrant(actor, grants, targetPath, roleToRevoke, at)) {
            return true;
        }
        Role strongest = strongestOnPath(actor, grants, targetPath, at);
        return strongest != null && strongest.atLeast(roleToRevoke)
                && grantedBy != null && grantedBy.equals(actor.id());
    }

    /** The actor's strongest alive grant on the target path, or null - the one computation both
     *  delegation rules fall out of (off the path, or not the actor's, confers nothing). */
    private static Role strongestOnPath(PrincipalRef actor, Collection<Grant> grants,
                                        ScopePath targetPath, Instant at) {
        if (actor.status() != PrincipalRef.Status.ACTIVE) {
            return null;
        }
        Role strongest = null;
        for (Grant grant : grants) {
            if (!grant.principalId().equals(actor.id())) {
                continue;
            }
            if (!grant.aliveAt(at) || !targetPath.contains(grant.scopeId())) {
                continue;
            }
            strongest = strongest == null ? grant.role() : Role.strongest(strongest, grant.role());
        }
        return strongest;
    }

    /** Rule 5's exception: an alive grant held at the platform root crosses the wall. */
    private static boolean holdsPlatformGrant(PrincipalRef principal, Collection<Grant> grants,
                                              ScopePath path, Instant at) {
        for (Grant grant : grants) {
            if (grant.principalId().equals(principal.id())
                    && grant.aliveAt(at)
                    && grant.scopeId().equals(path.root().id())) {
                return true;
            }
        }
        return false;
    }
}
