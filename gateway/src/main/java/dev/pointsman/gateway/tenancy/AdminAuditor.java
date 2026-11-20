package dev.pointsman.gateway.tenancy;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Writes the {@link AdminAuditEvent} row for a control-plane mutation, <b>joining the caller's
 * transaction</b>: called from inside the mutating {@code @Transactional} service method, so the audit
 * row commits iff the mutation commits and a rollback leaves no row. This is deliberately the opposite
 * of {@code IdentityAdminService}'s after-commit invalidation and the async usage writer — audit
 * integrity means mutation-and-record are atomic, so a failure to audit fails the mutation too.
 *
 * <p>The actor is the authenticated admin's username from the {@link SecurityContextHolder};
 * {@code "system"} when none is present (startup seeding, tests).
 *
 * <p><b>Accepted scope - mutations only:</b> a denied action (403 from the authorization seam -
 * {@code ControlPlaneAuthz} / {@code WorkspaceScope} / {@code UserScope}; no {@code @PreAuthorize}
 * remains on the admin controllers - a 409
 * status-model rejection, a failed login) leaves no row; the trail answers "who changed what", not
 * "who tried". Auditing denied admin actions is a recorded v0.2 item (docs/ROADMAP.md).
 */
@Component
public class AdminAuditor {

    private final AdminAuditEventRepository events;

    public AdminAuditor(AdminAuditEventRepository events) {
        this.events = events;
    }

    /** Records one mutation. {@code detail} is small action context — never secrets, never raw keys. */
    public void record(String action, String targetType, Object targetId, Map<String, Object> detail) {
        events.save(new AdminAuditEvent(currentActor(), action, targetType,
                targetId == null ? null : targetId.toString(), detail));
    }

    private static String currentActor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && auth.getName() != null ? auth.getName() : "system";
    }
}
