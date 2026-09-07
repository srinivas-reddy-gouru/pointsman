package dev.pointsman.gateway.core.authz;

import dev.pointsman.gateway.core.grant.Grant;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.principal.PrincipalRef;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * CORE-1a: the decision, exercised exhaustively while it is cheap. The fixture is the
 * design's own cast (Part 0.3): tenant Apple holding group Health holding project
 * Summarizer, tenant Contoso holding one group, and the platform root above both.
 *
 * <p>Named pins carry the properties (each is one rule, and each mutation in the
 * stop-and-show reddens its own); the exhaustive table enumerates the single-grant space -
 * every (grant scope x target path x role x required x expiry x status x principal tenant)
 * combination - against an independently restated oracle. Time is always the injected AT;
 * nothing here sleeps or reads a clock.
 */
class AuthzDecisionTest {

    private static final Instant AT = Instant.parse("2030-01-01T00:00:00Z");
    private static final Instant PAST = AT.minusSeconds(3600);
    private static final Instant FUTURE = AT.plusSeconds(3600);

    private static final ScopeRef PLATFORM = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.PLATFORM);
    private static final ScopeRef APPLE = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.TENANT);
    private static final ScopeRef HEALTH = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.GROUP);
    private static final ScopeRef SUMMARIZER = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.GROUP);
    private static final ScopeRef CONTOSO = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.TENANT);
    private static final ScopeRef CONTOSO_GROUP = new ScopeRef(UUID.randomUUID(), ScopeRef.Kind.GROUP);

    private static final ScopePath PLATFORM_PATH = new ScopePath(List.of(PLATFORM));
    private static final ScopePath APPLE_PATH = new ScopePath(List.of(APPLE, PLATFORM));
    private static final ScopePath HEALTH_PATH = new ScopePath(List.of(HEALTH, APPLE, PLATFORM));
    private static final ScopePath SUMMARIZER_PATH =
            new ScopePath(List.of(SUMMARIZER, HEALTH, APPLE, PLATFORM));
    private static final ScopePath CONTOSO_PATH = new ScopePath(List.of(CONTOSO, PLATFORM));
    private static final ScopePath CONTOSO_GROUP_PATH =
            new ScopePath(List.of(CONTOSO_GROUP, CONTOSO, PLATFORM));

    private static PrincipalRef active(UUID tenantId) {
        return new PrincipalRef(UUID.randomUUID(), PrincipalRef.Kind.HUMAN,
                PrincipalRef.Status.ACTIVE, tenantId);
    }

    private static Grant grant(PrincipalRef p, ScopeRef scope, Role role) {
        return new Grant(p.id(), scope.id(), role, null);
    }

    // -- rule 3, direction one: grants only add ------------------------------------------

    @Test
    @DisplayName("grants only add: OWNER at the tenant plus VIEWER at the group is still OWNER at the group")
    void grantsOnlyAdd() {
        PrincipalRef sarah = active(APPLE.id());
        List<Grant> grants = List.of(grant(sarah, APPLE, Role.OWNER), grant(sarah, HEALTH, Role.VIEWER));
        assertThat(Authz.effectiveRole(sarah, grants, HEALTH_PATH, AT))
                .as("the weaker grant lower down must not subtract - this surprises people and is correct")
                .contains(Role.OWNER);
        assertThat(Authz.allow(sarah, grants, HEALTH_PATH, Role.OWNER, AT)).isTrue();
        // and the reverse composition: stronger below, weaker above
        List<Grant> reversed = List.of(grant(sarah, APPLE, Role.VIEWER), grant(sarah, HEALTH, Role.ADMIN));
        assertThat(Authz.effectiveRole(sarah, reversed, HEALTH_PATH, AT)).contains(Role.ADMIN);
        assertThat(Authz.effectiveRole(sarah, reversed, APPLE_PATH, AT))
                .as("at the parent, only the parent grant counts")
                .contains(Role.VIEWER);
    }

    // -- rule 3, direction two: authority never flows upward, at every depth --------------

    @Test
    @DisplayName("authority never flows upward: a grant at any depth gives nothing at any ancestor")
    void authorityNeverFlowsUpward() {
        PrincipalRef priya = active(APPLE.id());
        // grant at the deepest node: nothing at group, tenant, or root
        List<Grant> atProject = List.of(grant(priya, SUMMARIZER, Role.OWNER));
        assertThat(Authz.allow(priya, atProject, HEALTH_PATH, Role.VIEWER, AT)).isFalse();
        assertThat(Authz.allow(priya, atProject, APPLE_PATH, Role.VIEWER, AT)).isFalse();
        // grant at the group: nothing at the tenant
        List<Grant> atGroup = List.of(grant(priya, HEALTH, Role.OWNER));
        assertThat(Authz.allow(priya, atGroup, APPLE_PATH, Role.VIEWER, AT)).isFalse();
        // grant at the tenant: nothing at the platform root
        List<Grant> atTenant = List.of(grant(priya, APPLE, Role.OWNER));
        assertThat(Authz.allow(priya, atTenant, PLATFORM_PATH, Role.VIEWER, AT)).isFalse();
        // and downward still works, so the asymmetry is the pin, not a broken fixture
        assertThat(Authz.allow(priya, atTenant, SUMMARIZER_PATH, Role.OWNER, AT)).isTrue();
    }

    // -- rule 5: the tenant wall, in both directions --------------------------------------

    @Test
    @DisplayName("the tenant wall holds in both directions, even against corrupted grant data")
    void tenantWallBothDirections() {
        // A principal in Apple somehow holding a grant AT a Contoso scope (by construction no
        // such grant should exist) - the wall still denies. Defense in depth: the path walk
        // alone would find this grant, so THIS scenario is what the wall check is for.
        PrincipalRef appleUser = active(APPLE.id());
        List<Grant> corruptedA = List.of(grant(appleUser, CONTOSO_GROUP, Role.OWNER));
        assertThat(Authz.allow(appleUser, corruptedA, CONTOSO_GROUP_PATH, Role.VIEWER, AT))
                .as("Apple cannot reach Contoso").isFalse();

        PrincipalRef contosoUser = active(CONTOSO.id());
        List<Grant> corruptedB = List.of(grant(contosoUser, APPLE, Role.OWNER));
        assertThat(Authz.allow(contosoUser, corruptedB, APPLE_PATH, Role.VIEWER, AT))
                .as("Contoso cannot reach Apple - isolation is proven in BOTH directions").isFalse();
    }

    @Test
    @DisplayName("platform grants cross the wall, and only platform grants")
    void platformGrantsCrossTheWall() {
        PrincipalRef operator = active(null);
        List<Grant> platformViewer = List.of(grant(operator, PLATFORM, Role.VIEWER));
        assertThat(Authz.allow(operator, platformViewer, CONTOSO_GROUP_PATH, Role.VIEWER, AT))
                .as("a platform grant reaches into any tenant").isTrue();
        assertThat(Authz.allow(operator, platformViewer, HEALTH_PATH, Role.ADMIN, AT))
                .as("but confers only its own strength").isFalse();

        // only platform grants: the strongest tenant-level grant does not cross
        PrincipalRef sarah = active(APPLE.id());
        List<Grant> appleOwner = List.of(grant(sarah, APPLE, Role.OWNER));
        assertThat(Authz.allow(sarah, appleOwner, CONTOSO_PATH, Role.VIEWER, AT)).isFalse();
    }

    // -- rule 4: expiry, both sides of the injected instant -------------------------------

    @Test
    @DisplayName("a grant expiring one instant before AT is dead; one instant after, alive; at AT exactly, dead")
    void expiryBoundary() {
        PrincipalRef raj = active(APPLE.id());
        Grant justExpired = new Grant(raj.id(), HEALTH.id(), Role.ADMIN, AT.minusNanos(1));
        assertThat(Authz.allow(raj, List.of(justExpired), HEALTH_PATH, Role.VIEWER, AT)).isFalse();

        Grant stillAlive = new Grant(raj.id(), HEALTH.id(), Role.ADMIN, AT.plusNanos(1));
        assertThat(Authz.allow(raj, List.of(stillAlive), HEALTH_PATH, Role.ADMIN, AT)).isTrue();

        // the exact instant: design 5.3 says "in the future", so expiring AT the evaluation
        // instant means expired - the chosen convention, pinned so it cannot drift silently
        Grant atExactly = new Grant(raj.id(), HEALTH.id(), Role.ADMIN, AT);
        assertThat(Authz.allow(raj, List.of(atExactly), HEALTH_PATH, Role.VIEWER, AT)).isFalse();
    }

    // -- rule 1: status ------------------------------------------------------------------

    @Test
    @DisplayName("a suspended or deleted principal is denied everything, whatever they hold")
    void inactiveDeniedEverything() {
        for (PrincipalRef.Status status : List.of(PrincipalRef.Status.SUSPENDED, PrincipalRef.Status.DELETED)) {
            PrincipalRef p = new PrincipalRef(UUID.randomUUID(), PrincipalRef.Kind.HUMAN, status, null);
            List<Grant> rootOwner = List.of(grant(p, PLATFORM, Role.OWNER));
            assertThat(Authz.allow(p, rootOwner, PLATFORM_PATH, Role.VIEWER, AT))
                    .as("OWNER at the root counts for nothing while " + status).isFalse();
            assertThat(Authz.allow(p, rootOwner, HEALTH_PATH, Role.VIEWER, AT)).isFalse();
        }
    }

    // -- rule 2: empty is deny -----------------------------------------------------------

    @Test
    @DisplayName("no grants means denied, and an empty grant set must not throw")
    void emptyIsDeny() {
        PrincipalRef nobody = active(APPLE.id());
        assertThatCode(() -> Authz.allow(nobody, List.of(), APPLE_PATH, Role.VIEWER, AT))
                .doesNotThrowAnyException();
        assertThat(Authz.allow(nobody, List.of(), APPLE_PATH, Role.VIEWER, AT)).isFalse();
        assertThat(Authz.effectiveRole(nobody, List.of(), APPLE_PATH, AT)).isEmpty();
    }

    // -- delegation ----------------------------------------------------------------------

    @Test
    @DisplayName("delegation: cannot grant above your own role")
    void cannotGrantAboveOwnRole() {
        PrincipalRef raj = active(APPLE.id());
        List<Grant> admin = List.of(grant(raj, HEALTH, Role.ADMIN));
        assertThat(Authz.mayGrant(raj, admin, HEALTH_PATH, Role.OWNER, AT))
                .as("an ADMIN promoting to OWNER is the failure the ladder exists to prevent")
                .isFalse();
    }

    /**
     * Review finding 8.20, RULED: handing out access is delegation-shaped, like handing out
     * structure (createScope already requires OWNER at the parent), so a grant must be STRICTLY
     * below the grantor's strongest role. Before, a VIEWER could grant VIEWER at any scope on its
     * path - the code did exactly what its message said ("at or below"), and the ruling changes
     * the rule, not the code's faithfulness to it.
     */
    @Test
    @DisplayName("delegation: cannot grant your OWN role - a VIEWER does not hand out VIEWER")
    void cannotGrantOwnRole() {
        PrincipalRef raj = active(APPLE.id());
        List<Grant> viewer = List.of(grant(raj, HEALTH, Role.VIEWER));
        assertThat(Authz.mayGrant(raj, viewer, HEALTH_PATH, Role.VIEWER, AT))
                .as("read access to a third party is a real power for a role named viewer").isFalse();
        List<Grant> admin = List.of(grant(raj, HEALTH, Role.ADMIN));
        assertThat(Authz.mayGrant(raj, admin, HEALTH_PATH, Role.ADMIN, AT))
                .as("and an ADMIN does not mint ADMINs").isFalse();
        assertThat(Authz.mayGrant(raj, admin, HEALTH_PATH, Role.DEVELOPER, AT))
                .as("strictly below still grants").isTrue();
    }

    @Test
    @DisplayName("delegation: an OWNER still grants OWNER - the top of the ladder must be delegable")
    void anOwnerMayGrantOwner() {
        PrincipalRef raj = active(APPLE.id());
        List<Grant> owner = List.of(grant(raj, APPLE, Role.OWNER));
        assertThat(Authz.mayGrant(raj, owner, HEALTH_PATH, Role.OWNER, AT)).isTrue();
    }

    @Test
    @DisplayName("revocation: the standing to grant, or a grant you created yourself")
    void revokeTakesTheStandingToGrantUnlessYouGrantedIt() {
        PrincipalRef raj = active(APPLE.id());
        PrincipalRef someoneElse = active(APPLE.id());
        List<Grant> viewer = List.of(grant(raj, HEALTH, Role.VIEWER));
        assertThat(Authz.mayRevoke(raj, viewer, HEALTH_PATH, Role.VIEWER, someoneElse.id(), AT))
                .as("a VIEWER cannot revoke another's VIEWER grant: no standing to grant it").isFalse();
        assertThat(Authz.mayRevoke(raj, viewer, HEALTH_PATH, Role.VIEWER, raj.id(), AT))
                .as("but may take back the one they created").isTrue();
        assertThat(Authz.mayRevoke(raj, viewer, HEALTH_PATH, Role.DEVELOPER, raj.id(), AT))
                .as("never above their own strength, even for their own grant").isFalse();
        assertThat(Authz.mayRevoke(raj, viewer, HEALTH_PATH, Role.VIEWER, null, AT))
                .as("an unknown author earns no allowance").isFalse();
        List<Grant> admin = List.of(grant(raj, HEALTH, Role.ADMIN));
        assertThat(Authz.mayRevoke(raj, admin, HEALTH_PATH, Role.VIEWER, someoneElse.id(), AT))
                .as("an ADMIN revokes a VIEWER grant whoever made it").isTrue();
    }

    @Test
    @DisplayName("delegation: cannot grant at a scope off your path")
    void cannotGrantOffPath() {
        PrincipalRef raj = active(APPLE.id());
        List<Grant> healthAdmin = List.of(grant(raj, HEALTH, Role.ADMIN));
        assertThat(Authz.mayGrant(raj, healthAdmin, APPLE_PATH, Role.VIEWER, AT))
                .as("a grant at the group reaches nothing at the tenant above it").isFalse();
        assertThat(Authz.mayGrant(raj, healthAdmin, CONTOSO_GROUP_PATH, Role.VIEWER, AT))
                .as("and nothing in a sibling tree").isFalse();
    }

    @Test
    @DisplayName("delegation: can grant strictly below your own role - equal is no longer yours to hand out (8.20)")
    void canGrantBelowNotEqual() {
        PrincipalRef raj = active(APPLE.id());
        List<Grant> admin = List.of(grant(raj, HEALTH, Role.ADMIN));
        assertThat(Authz.mayGrant(raj, admin, HEALTH_PATH, Role.ADMIN, AT))
                .as("re-derived 2026-09-05: equal used to grant; the ruling made it strictly below").isFalse();
        assertThat(Authz.mayGrant(raj, admin, HEALTH_PATH, Role.VIEWER, AT)).isTrue();
        assertThat(Authz.mayGrant(raj, admin, SUMMARIZER_PATH, Role.DEVELOPER, AT))
                .as("the grant reaches downward, like all authority").isTrue();
    }

    @Test
    @DisplayName("delegation does not trust the collection: another principal's stronger grant raises nothing")
    void othersGrantsConferNothingInDelegation() {
        PrincipalRef raj = active(APPLE.id());
        PrincipalRef sarah = active(APPLE.id());
        List<Grant> mixed = List.of(grant(raj, HEALTH, Role.ADMIN), grant(sarah, HEALTH, Role.OWNER));
        assertThat(Authz.mayGrant(raj, mixed, HEALTH_PATH, Role.OWNER, AT))
                .as("a call site may pass a wider collection than the actor's own - somebody "
                        + "else's OWNER must not let the actor delegate OWNER; authority computed "
                        + "from data whose ownership was never confirmed is the published "
                        + "escalation shape")
                .isFalse();
        assertThat(Authz.mayGrant(raj, mixed, HEALTH_PATH, Role.DEVELOPER, AT))
                .as("while the actor's own ADMIN still delegates DEVELOPER out of the same collection")
                .isTrue();
    }

    @Test
    @DisplayName("a non-ACTIVE actor delegates nothing, whatever they hold")
    void inactiveActorDelegatesNothing() {
        for (PrincipalRef.Status status : List.of(PrincipalRef.Status.SUSPENDED, PrincipalRef.Status.DELETED)) {
            PrincipalRef actor = new PrincipalRef(UUID.randomUUID(), PrincipalRef.Kind.HUMAN,
                    status, APPLE.id());
            List<Grant> owner = List.of(grant(actor, HEALTH, Role.OWNER));
            assertThat(Authz.mayGrant(actor, owner, HEALTH_PATH, Role.VIEWER, AT))
                    .as("OWNER at the scope counts for nothing while " + status).isFalse();
        }
    }

    // -- the exhaustive table ------------------------------------------------------------

    @Test
    @DisplayName("exhaustive: every single-grant combination agrees with the independently restated rules")
    void exhaustiveSingleGrantSpace() {
        List<ScopeRef> grantScopes = List.of(PLATFORM, APPLE, HEALTH, SUMMARIZER, CONTOSO);
        List<ScopePath> targets = List.of(PLATFORM_PATH, APPLE_PATH, HEALTH_PATH,
                SUMMARIZER_PATH, CONTOSO_PATH, CONTOSO_GROUP_PATH);
        List<Instant> expiries = new java.util.ArrayList<>(List.of(PAST, FUTURE));
        expiries.add(null);
        List<UUID> principalTenants = new java.util.ArrayList<>(List.of(APPLE.id(), CONTOSO.id()));
        principalTenants.add(null);

        int cases = 0;
        for (ScopeRef grantScope : grantScopes)
            for (ScopePath target : targets)
                for (Role role : Role.values())
                    for (Role required : Role.values())
                        for (Instant expiry : expiries)
                            for (PrincipalRef.Status status : PrincipalRef.Status.values())
                                for (UUID tenant : principalTenants) {
                                    PrincipalRef p = new PrincipalRef(UUID.randomUUID(),
                                            PrincipalRef.Kind.HUMAN, status, tenant);
                                    Grant g = new Grant(p.id(), grantScope.id(), role, expiry);
                                    boolean actual = Authz.allow(p, List.of(g), target, required, AT);
                                    boolean expected = oracle(status, tenant, grantScope, role,
                                            expiry, target, required);
                                    assertThat(actual)
                                            .as("grant %s@%s expiry=%s status=%s tenant=%s target=%s required=%s",
                                                    role, grantScope.kind(), expiry, status, tenant,
                                                    target.target().kind(), required)
                                            .isEqualTo(expected);
                                    cases++;
                                }
        assertThat(cases).isEqualTo(5 * 6 * 4 * 4 * 3 * 3 * 3);
    }

    /** The six rules, restated independently of the implementation. */
    private static boolean oracle(PrincipalRef.Status status, UUID principalTenant,
                                  ScopeRef grantScope, Role role, Instant expiry,
                                  ScopePath target, Role required) {
        if (status != PrincipalRef.Status.ACTIVE) return false;                       // rule 1
        boolean alive = expiry == null || expiry.isAfter(AT);                         // rule 4
        boolean crossTenant = !Objects.equals(target.tenantId(), principalTenant);
        boolean platformGrant = alive && grantScope.kind() == ScopeRef.Kind.PLATFORM;
        if (crossTenant && !platformGrant) return false;                              // rule 5
        if (!alive || !target.contains(grantScope.id())) return false;                // rules 2, 4
        return role.atLeast(required);                                                // rules 3, 6
    }
}
