package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.core.shadow.ShadowAuthz;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.UUID;

/**
 * CORE-4: the controller-facing name of the authorization seam. Converted endpoints call one
 * of the two require methods instead of carrying {@code @PreAuthorize}; both route through
 * {@link ShadowAuthz#decide}, so every converted endpoint inherits the shadow, the fallback,
 * the counters and the decision flag with no new code. The flag defaults to ON
 * ({@code pointsman.authz.core.decides:true} in ShadowAuthz): the core decides and the old
 * evaluation is the fallback on a gap the core cannot answer. With the flag off the old
 * evaluation decides and the new model only compares - conversion changes no behaviour.
 *
 * <p><b>requireAtLeast, not require:</b> the semantics are a FLOOR - the caller's strongest
 * role on the target's path must be at least the minimum, so OWNER satisfies a requirement
 * of ADMIN. A reader who assumes an exact match will eventually write something wrong, and
 * the name is the cheapest place to prevent that permanently.
 *
 * <p><b>Two refusal shapes, chosen by method name</b> (the ruled principle: not-found when
 * the identifier is opaque and confirming its existence would leak; forbidden when the
 * caller already knows the target exists):
 * <ul>
 *   <li>{@link #requireAtLeast} refuses with Spring's {@link AccessDeniedException}, which
 *       the {@code GatewayExceptionHandler} maps to the SAME 403 permission_error envelope
 *       a {@code @PreAuthorize} denial produces today - byte-identical by construction.</li>
 *   <li>{@link #requireAtLeastOrNotFound} refuses with the caller's not-found, for the
 *       probe-guarded rows where foreign and missing must stay indistinguishable.</li>
 * </ul>
 *
 * <p>The old-world evaluation is passed in by the call site as a boolean, exactly as
 * {@link WorkspaceScope}'s gates do - preserved as written, never reconstructed, so the seam
 * compares the REAL old answer. {@link #oldOperatorRule()} is the shared group-one
 * evaluation (the literal meaning of {@code hasRole('ADMIN')}).
 *
 * <p>The outer wall stands here as it does in WorkspaceScope: if the seam itself throws -
 * which its own contract already forbids - the old decision is served.
 */
@Component
public class ControlPlaneAuthz {

    private final ShadowAuthz seam;

    public ControlPlaneAuthz(ShadowAuthz seam) {
        this.seam = seam;
    }

    /** The group-one old evaluation, preserved as written: a global ADMIN account. */
    public boolean oldOperatorRule() {
        GatewayUserPrincipal actor = principal();
        return actor != null && actor.getRole() == Role.ADMIN;
    }

    /**
     * The group-two (shape-two) old evaluation, preserved as written: the SpEL forms
     * {@code hasRole('ADMIN') or ((hasRole(..) or ..) and authentication.principal.orgId == #org)}.
     * The admitted org-scoped roles are passed explicitly, so each call site reads exactly as
     * its annotation did (SpEL {@code ==} on UUIDs is {@code equals}, null-safe here via
     * {@link Objects#equals}).
     */
    public boolean oldOwnOrgRule(UUID orgId, Role... admitted) {
        GatewayUserPrincipal actor = principal();
        if (actor == null) {
            return false;
        }
        if (actor.getRole() == Role.ADMIN) {
            return true;
        }
        for (Role role : admitted) {
            if (actor.getRole() == role && Objects.equals(actor.getOrgId(), orgId)) {
                return true;
            }
        }
        return false;
    }

    /** The shape-three pre-filter, preserved as written: {@code hasAnyRole(...)} - a role-family
     *  gate with no target. Its only surviving job is choosing the refusal CODE in
     *  {@link #requireAtLeastLayered}; the decision itself is the seam's. */
    public boolean oldAnyRoleRule(Role... roles) {
        GatewayUserPrincipal actor = principal();
        if (actor == null) {
            return false;
        }
        for (Role role : roles) {
            if (actor.getRole() == role) {
                return true;
            }
        }
        return false;
    }

    /** The shape-three body check, preserved as written (the KeyScope / ObserveController
     *  idiom): an org-scoped principal sees only its own org's objects; a global principal
     *  (orgId null) sees all. An object whose owning org is null is visible to nobody
     *  org-scoped - equals(null) is false, exactly as the old checks behaved. */
    public boolean oldOrgVisibilityRule(UUID ownerOrgId) {
        GatewayUserPrincipal actor = principal();
        return actor != null
                && (actor.getOrgId() == null || actor.getOrgId().equals(ownerOrgId));
    }

    /**
     * Shape three's WRITE rows, where the old refusal is LAYERED: the role pre-filter refused
     * with 403 (a VIEWER never even reached the body), and the probe guard refused with 404
     * (a foreign key looks missing). ONE decision through the seam; a refusal keeps today's
     * code, chosen by which OLD layer would have refused - so refusal codes do not change
     * anywhere, which is the ruled invariant of this conversion.
     */
    public void requireAtLeastLayered(String gate, ShadowAuthz.TargetKind targetKind, UUID targetId,
                                      dev.pointsman.gateway.core.grant.Role minimum,
                                      boolean oldPreFilter, boolean oldConfined, String notFoundDetail) {
        if (!allowed(gate, targetKind, targetId, minimum, oldPreFilter && oldConfined)) {
            if (!oldPreFilter) {
                throw new AccessDeniedException("Access denied");
            }
            throw AdminException.notFound(notFoundDetail);
        }
    }

    /** Floor check refusing with the @PreAuthorize-identical 403 (permission_error). */
    public void requireAtLeast(String gate, ShadowAuthz.TargetKind targetKind, UUID targetId,
                               dev.pointsman.gateway.core.grant.Role minimum, boolean oldAllowed) {
        if (!allowed(gate, targetKind, targetId, minimum, oldAllowed)) {
            throw new AccessDeniedException("Access denied");
        }
    }

    /** Floor check refusing with not-found: foreign and missing stay byte-identical. */
    public void requireAtLeastOrNotFound(String gate, ShadowAuthz.TargetKind targetKind, UUID targetId,
                                         dev.pointsman.gateway.core.grant.Role minimum, boolean oldAllowed,
                                         String notFoundDetail) {
        if (!allowed(gate, targetKind, targetId, minimum, oldAllowed)) {
            throw AdminException.notFound(notFoundDetail);
        }
    }

    private boolean allowed(String gate, ShadowAuthz.TargetKind targetKind, UUID targetId,
                            dev.pointsman.gateway.core.grant.Role minimum, boolean oldAllowed) {
        GatewayUserPrincipal actor = principal();
        if (actor == null) {
            // Non-human authentication behind the /admin chain: both worlds refuse.
            return false;
        }
        try {
            return seam.decide(gate, actor.getAccountId(), targetKind, targetId, minimum, oldAllowed);
        } catch (Throwable ignored) {
            // the bridge can never break a request - even a seam that throws outright
            return oldAllowed;
        }
    }

    private static GatewayUserPrincipal principal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof GatewayUserPrincipal p ? p : null;
    }
}
