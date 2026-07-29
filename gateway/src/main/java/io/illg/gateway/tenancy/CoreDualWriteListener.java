package io.illg.gateway.tenancy;

import io.illg.gateway.core.store.CoreProjector;
import io.illg.gateway.identity.App;
import io.illg.gateway.identity.Organization;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostRemove;
import jakarta.persistence.PostUpdate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * CORE-3a: the dual-write hook. Attached via {@code @EntityListeners} to the four old-world
 * entities whose lifecycles the projection mirrors, it hands each event to
 * {@link CoreProjector} so the new world's counterpart appears IN THE SAME TRANSACTION as the
 * old write. The hook sits at the JPA lifecycle level deliberately: 24 test classes (and any
 * future code path) save these entities through repositories directly, so a service-level hook
 * would mirror only some creations.
 *
 * <p>Only the mutation paths that EXIST at HEAD are mirrored: entity creation, the account
 * enabled toggle ({@code @PostUpdate} - the only account mutation), and membership removal
 * ({@code @PostRemove} - the only deletion path; there is no org/app deletion or role change
 * to mirror). Org/app renames and limit edits also pass through {@code @PostUpdate} and are
 * deliberately not mirrored - scope display names are cosmetic to authorization.
 *
 * <p>TWO LOAD-BEARING MECHANICS:
 * <ul>
 *   <li><b>The projection runs inline, on JDBC.</b> With app-assigned UUIDs these events fire
 *       in the middle of the COMMIT-TIME flush - after Spring's beforeCommit synchronizations
 *       have already run, so there is no later same-transaction hook to defer to, and issuing
 *       repository saves mid-flush would re-enter the flush. The projector therefore writes
 *       plain JDBC on the transaction's own connection (see {@link CoreProjector}), which is
 *       safe mid-flush. A projector failure propagates, fails the flush, and rolls the
 *       old-world write back with it - the same-tx ruling. Deliberately NO try/catch here:
 *       a silently unprojected row is the one outcome the ruling forbids.</li>
 *   <li><b>Lazy projector.</b> Hibernate resolves this listener through Spring's bean
 *       container while the EntityManagerFactory is still being BUILT; the
 *       {@link ObjectProvider} defers projector resolution to the first event. In sliced test
 *       contexts that do not register these beans, Hibernate falls back to the no-arg
 *       constructor and the listener is inert - those contexts have no core store to write to,
 *       which is a property of the TEST slice, never of a running gateway.</li>
 * </ul>
 */
@Component
public class CoreDualWriteListener {

    private final ObjectProvider<CoreProjector> projectorProvider;

    /** Hibernate's fallback path in bean-less (sliced test) contexts: inert. */
    public CoreDualWriteListener() {
        this.projectorProvider = null;
    }

    @Autowired
    public CoreDualWriteListener(ObjectProvider<CoreProjector> projectorProvider) {
        this.projectorProvider = projectorProvider;
    }

    @PostPersist
    public void created(Object entity) {
        CoreProjector projector = projector();
        if (projector == null) {
            return;
        }
        if (entity instanceof Organization org) {
            projector.projectOrganization(
                    org.getId(), org.getName(), org.getStatus().name(), org.getCreatedAt());
        } else if (entity instanceof App app) {
            projector.projectApp(
                    app.getId(), app.getOrgId(), app.getName(), app.getStatus().name(), app.getCreatedAt());
        } else if (entity instanceof AdminAccount account) {
            projector.projectAccount(
                    account.getId(), account.getUsername(), account.getRole().name(),
                    account.getOrgId(), account.isEnabled(), account.getCreatedAt());
        } else if (entity instanceof WorkspaceMembership membership) {
            projector.projectMembership(
                    membership.getId(), membership.getAccountId(), membership.getWorkspaceId(),
                    membership.getWorkspaceRole().name(), membership.getCreatedAt());
        }
    }

    @PostUpdate
    public void updated(Object entity) {
        CoreProjector projector = projector();
        if (projector == null) {
            return;
        }
        if (entity instanceof AdminAccount account) {
            projector.accountEnabledChanged(account.getId(), account.isEnabled(), Instant.now());
        }
    }

    @PostRemove
    public void removed(Object entity) {
        CoreProjector projector = projector();
        if (projector == null) {
            return;
        }
        if (entity instanceof WorkspaceMembership membership) {
            projector.membershipRemoved(membership.getId(), Instant.now());
        }
    }

    private CoreProjector projector() {
        return projectorProvider == null ? null : projectorProvider.getIfAvailable();
    }
}
