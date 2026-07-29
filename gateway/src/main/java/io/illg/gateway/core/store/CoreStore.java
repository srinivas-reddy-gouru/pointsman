package io.illg.gateway.core.store;

import io.illg.gateway.core.grant.Grant;
import io.illg.gateway.core.grant.Role;
import io.illg.gateway.core.principal.PrincipalRef;
import io.illg.gateway.core.scope.ScopePath;
import io.illg.gateway.core.scope.ScopeRef;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The tenancy core's storage facade (CORE-1b): entities in, domain records out, mapping
 * EXPLICIT and nowhere else. Nothing outside {@code core} references this yet - no endpoint,
 * nothing on any request path.
 *
 * <p><b>Path maintenance lives here and only here.</b> {@link #createScope} computes the
 * child's materialized path from the parent's (id-based, root-first, including self), so no
 * caller can create a scope with an inconsistent path. Re-parenting is deliberately
 * unimplemented in this slice.
 *
 * <p><b>The app-enforced constraints.</b> Three uniqueness rules are PostgreSQL partial
 * indexes that the H2 fast suite never sees (its schema comes from ddl-auto, not Flyway), so
 * they are enforced here first, with the index as the backstop: a single platform root, one
 * alive grant per principal per scope, and email uniqueness within a tenant (including the
 * null-tenant platform-staff case the partial index cannot cover even on PostgreSQL).
 *
 * <p><b>Time is a parameter</b> on every method that needs an instant, per the arc rule.
 */
@Component
public class CoreStore {

    private static final String PATH_SEPARATOR = "/";

    private final ScopeRepository scopes;
    private final PrincipalRepository principals;
    private final GrantRepository grants;

    public CoreStore(ScopeRepository scopes, PrincipalRepository principals, GrantRepository grants) {
        this.scopes = scopes;
        this.principals = principals;
        this.grants = grants;
    }

    // -- scopes ------------------------------------------------------------------------

    /** Creates the single platform root. Refused if one already exists (app wall; index backstop). */
    @Transactional
    public ScopeRef createRoot(String name, String slug, UUID createdBy, Instant at) {
        if (scopes.existsByKind(ScopeRef.Kind.PLATFORM.name())) {
            throw new IllegalStateException("a platform root already exists - there is exactly one, ever");
        }
        UUID id = UUID.randomUUID();
        ScopeEntity root = new ScopeEntity(id, null, ScopeRef.Kind.PLATFORM.name(), name, slug,
                id.toString(), 0, "ACTIVE", at, createdBy);
        scopes.save(root);
        return toScopeRef(root);
    }

    /**
     * Creates a child scope. THE one place the materialized path is computed: parent's path
     * plus the child's own id. Sibling slug collisions are refused here (index backstop).
     */
    @Transactional
    public ScopeRef createScope(UUID parentId, ScopeRef.Kind kind, String name, String slug,
                                UUID createdBy, Instant at) {
        if (kind == ScopeRef.Kind.PLATFORM) {
            throw new IllegalArgumentException("the platform root is created once via createRoot, never as a child");
        }
        ScopeEntity parent = scopes.findById(parentId)
                .orElseThrow(() -> new IllegalArgumentException("parent scope does not exist: " + parentId));
        if (kind == ScopeRef.Kind.TENANT && !parent.getKind().equals(ScopeRef.Kind.PLATFORM.name())) {
            throw new IllegalArgumentException("a TENANT sits directly below the platform root (design Part 1)");
        }
        if (scopes.findByParentIdAndSlug(parentId, slug).isPresent()) {
            throw new IllegalArgumentException("slug '" + slug + "' already exists under this parent - "
                    + "siblings cannot collide");
        }
        UUID id = UUID.randomUUID();
        ScopeEntity child = new ScopeEntity(id, parentId, kind.name(), name, slug,
                parent.getPath() + PATH_SEPARATOR + id, parent.getDepth() + 1, "ACTIVE", at, createdBy);
        scopes.save(child);
        return toScopeRef(child);
    }

    public Optional<ScopeRef> findScope(UUID id) {
        return scopes.findById(id).map(CoreStore::toScopeRef);
    }

    public List<ScopeRef> children(UUID parentId) {
        return scopes.findByParentId(parentId).stream().map(CoreStore::toScopeRef).toList();
    }

    /**
     * The path load - the hottest structural read in the system, run (eventually) on every
     * authorization decision. Exactly TWO queries by construction: one read of the target
     * scope (whose path column names every ancestor id), then ONE IN-query fetching all of
     * them together. Never recursive, never a query per ancestor - CoreStoreTest pins the
     * count, not just the result.
     *
     * <p>Ordering: the path column is root-first; {@code ScopePath} wants target-first. The
     * reversal happens here, explicitly, and is pinned - a reversed path would produce
     * silently wrong authorization answers wherever it survived construction.
     */
    @Transactional(readOnly = true)
    public Optional<ScopePath> loadPath(UUID scopeId) {
        Optional<ScopeEntity> targetRow = scopes.findById(scopeId);           // query 1
        if (targetRow.isEmpty()) {
            return Optional.empty();
        }
        List<UUID> rootFirst = Arrays.stream(targetRow.get().getPath().split(PATH_SEPARATOR))
                .map(UUID::fromString)
                .toList();
        Map<UUID, ScopeEntity> byId = scopes.findAllById(rootFirst).stream() // query 2, one IN
                .collect(Collectors.toMap(ScopeEntity::getId, Function.identity()));
        List<ScopeRef> targetFirst = new ArrayList<>(rootFirst.size());
        for (int i = rootFirst.size() - 1; i >= 0; i--) {
            ScopeEntity row = byId.get(rootFirst.get(i));
            if (row == null) {
                throw new IllegalStateException("path of scope " + scopeId
                        + " names an ancestor that does not exist: " + rootFirst.get(i));
            }
            targetFirst.add(toScopeRef(row));
        }
        return Optional.of(new ScopePath(targetFirst));
    }

    // -- principals --------------------------------------------------------------------

    @Transactional
    public PrincipalRef createPrincipal(PrincipalRef.Kind kind, UUID tenantId, String displayName,
                                        String email, Instant at) {
        if (email != null) {
            Optional<PrincipalEntity> clash = tenantId == null
                    ? principals.findByTenantIdIsNullAndEmail(email)
                    : principals.findByTenantIdAndEmail(tenantId, email);
            if (clash.isPresent()) {
                throw new IllegalArgumentException("email '" + email + "' already exists "
                        + (tenantId == null ? "among platform staff" : "in this tenant"));
            }
        }
        PrincipalEntity row = new PrincipalEntity(UUID.randomUUID(), kind.name(), tenantId,
                displayName, email, PrincipalRef.Status.ACTIVE.name(), at);
        principals.save(row);
        return toPrincipalRef(row);
    }

    public Optional<PrincipalRef> findPrincipal(UUID id) {
        return principals.findById(id).map(CoreStore::toPrincipalRef);
    }

    // -- grants ------------------------------------------------------------------------

    /** One alive grant per principal per scope (app wall; partial index backstop on PostgreSQL). */
    @Transactional
    public UUID createGrant(UUID principalId, UUID scopeId, Role role, String source,
                            Instant expiresAt, UUID grantedBy, Instant at) {
        if (grants.findByPrincipalIdAndScopeIdAndRevokedAtIsNull(principalId, scopeId).isPresent()) {
            throw new IllegalStateException("an alive grant already exists for this principal at this "
                    + "scope - role changes are revoke-then-grant, which preserves history");
        }
        GrantEntity row = new GrantEntity(UUID.randomUUID(), principalId, scopeId, role.name(),
                source, expiresAt, grantedBy, at, null);
        grants.save(row);
        return row.getId();
    }

    @Transactional
    public void revokeGrant(UUID grantId, Instant at) {
        GrantEntity row = grants.findById(grantId)
                .orElseThrow(() -> new IllegalArgumentException("grant does not exist: " + grantId));
        row.revoke(at);
        grants.save(row);
    }

    /** Every alive grant for the principal: not revoked, not expired at the given instant. */
    @Transactional(readOnly = true)
    public List<Grant> aliveGrantsFor(UUID principalId, Instant at) {
        return grants.findAlive(principalId, at).stream().map(CoreStore::toGrant).toList();
    }

    // -- the explicit mapping ------------------------------------------------------------

    static ScopeRef toScopeRef(ScopeEntity e) {
        return new ScopeRef(e.getId(), ScopeRef.Kind.valueOf(e.getKind()));
    }

    static PrincipalRef toPrincipalRef(PrincipalEntity e) {
        return new PrincipalRef(e.getId(), PrincipalRef.Kind.valueOf(e.getKind()),
                PrincipalRef.Status.valueOf(e.getStatus()), e.getTenantId());
    }

    static Grant toGrant(GrantEntity e) {
        return new Grant(e.getPrincipalId(), e.getScopeId(), Role.valueOf(e.getRole()), e.getExpiresAt());
    }
}
