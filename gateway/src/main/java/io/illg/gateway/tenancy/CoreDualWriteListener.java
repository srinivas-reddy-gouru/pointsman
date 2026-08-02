package io.illg.gateway.tenancy;

import io.illg.gateway.core.store.CoreProjector;
import io.illg.gateway.identity.ApiKey;
import io.illg.gateway.identity.App;
import io.illg.gateway.identity.Organization;
import io.illg.gateway.identity.User;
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
 * to mirror). Org/app renames also pass through {@code @PostUpdate} and are deliberately not
 * mirrored - scope display names are cosmetic to authorization.
 *
 * <h2>The limit dual-write rides the same hook (the limits arc)</h2>
 * Every persist and update of the four limit-bearing entities re-projects that row's limit
 * columns into {@code limit_rules} (V31's runtime twin - {@link CoreProjector}'s limit methods),
 * in the SAME transaction, failing with the old write. Clearing a column DELETES its rule
 * (removing a limit must remove its rule); an entity removal takes its rules with it.
 * CONCURRENCY WRITES NOTHING here - it does not project (a gauge, not a counter). Nothing reads
 * the rules yet; the columns still decide.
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
        projectLimits(projector, entity);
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
        projectLimits(projector, entity);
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
        if (entity instanceof Organization org) {
            projector.removeLimitRules("org", org.getId());
        } else if (entity instanceof App app) {
            projector.removeLimitRules("app", app.getId());
        } else if (entity instanceof User user) {
            projector.removeLimitRules("user", user.getId());
        } else if (entity instanceof ApiKey key) {
            projector.removeLimitRules("key", key.getId());
        }
    }

    /** The limits arc's dual-write: every persist/update re-projects the row's limit columns
     *  (V31's runtime twin). Concurrency is deliberately absent - it does not project. */
    private static void projectLimits(CoreProjector projector, Object entity) {
        if (entity instanceof Organization org) {
            projector.projectOrganizationLimits(org.getId(), org.getRpmLimit(), org.getTpmLimit(),
                    org.getMaxBudget(), windowName(org.getBudgetWindow()));
        } else if (entity instanceof App app) {
            projector.projectAppLimits(app.getId(), app.getRpmLimit(), app.getTpmLimit(),
                    app.getMaxBudget(), windowName(app.getBudgetWindow()));
        } else if (entity instanceof User user) {
            projector.projectUserLimits(user.getId(), user.getOrgId(), user.getAppId(),
                    user.getRpmLimit(), user.getTpmLimit(), user.getMaxBudget(),
                    windowName(user.getBudgetWindow()));
        } else if (entity instanceof ApiKey key) {
            projector.projectKeyLimits(key.getId(), key.getScopeId(), key.getAppId(), key.getOrgId(),
                    key.getRpmLimit(), key.getTpmLimit(), key.getMaxBudget());
        }
    }

    private static String windowName(BudgetReset window) {
        return window == null ? null : window.name();
    }

    private CoreProjector projector() {
        return projectorProvider == null ? null : projectorProvider.getIfAvailable();
    }
}
