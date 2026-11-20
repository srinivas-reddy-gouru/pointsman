package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.grant.Grant;
import dev.pointsman.gateway.core.grant.Role;
import dev.pointsman.gateway.core.principal.PrincipalRef;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.scope.ScopeRef;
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
 * EXPLICIT and nowhere else. It is on the request path and behind endpoints now:
 * {@code IdentityResolver} loads a credential's path through it on every bundle build,
 * {@code IdentityAdminService} walks door scopes through it, and {@code ScopeAdminController}
 * is the scope/grant/policy API over it. (The CORE-1b text said nothing outside {@code core}
 * referenced it; corrected 2026-09-03.)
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
    private final PolicyValueRepository policyValues;

    public CoreStore(ScopeRepository scopes, PrincipalRepository principals,
                     GrantRepository grants, PolicyValueRepository policyValues) {
        this.scopes = scopes;
        this.principals = principals;
        this.grants = grants;
        this.policyValues = policyValues;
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

    /** The authoring surface's read shape (Arc A): everything the tree UI shows about one scope. */
    public record ScopeDetails(UUID id, UUID parentId, ScopeRef.Kind kind, String name,
                               String slug, int depth, String status) { }

    public Optional<ScopeDetails> scopeDetails(UUID id) {
        return scopes.findById(id).map(CoreStore::toDetails);
    }

    public List<ScopeDetails> childrenDetails(UUID parentId) {
        return scopes.findByParentId(parentId).stream().map(CoreStore::toDetails).toList();
    }

    /** Control-plane browsing only; filters and limits run in the database before mapping. */
    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<ScopeDetails> browseScopes(UUID parent, String search,
            org.springframework.data.domain.Pageable page, boolean descendants) {
        if (!descendants) return scopes.browseChildren(parent, search, page).map(CoreStore::toDetails);
        var row = scopes.findById(parent).orElseThrow(() -> new IllegalArgumentException("unknown scope"));
        return scopes.browsePath(row.getPath(), search, page).map(CoreStore::toDetails);
    }

    @Transactional(readOnly = true)
    public List<ScopeDetails> scopePathDetails(UUID id) {
        var target = scopes.findById(id).orElseThrow(() -> new IllegalArgumentException("unknown scope"));
        var ids = Arrays.stream(target.getPath().split(PATH_SEPARATOR)).map(UUID::fromString).toList();
        var found = scopes.findAllById(ids).stream().collect(Collectors.toMap(ScopeEntity::getId, Function.identity()));
        return ids.stream().map(found::get).map(CoreStore::toDetails).toList();
    }

    /** The single platform root, if projected - the tree UI's entry point. */
    public Optional<ScopeDetails> root() {
        return scopes.findByParentIdIsNull().map(CoreStore::toDetails);
    }

    private static ScopeDetails toDetails(ScopeEntity e) {
        return new ScopeDetails(e.getId(), e.getParentId(), ScopeRef.Kind.valueOf(e.getKind()),
                e.getName(), e.getSlug(), e.getDepth(), e.getStatus());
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

    /**
     * A credential's {@link ScopePath} together with the SOURCE identifier each scope on that
     * path was derived from. Called by {@code IdentityResolver.resolvePath} on every identity
     * cache miss (Arc D2), so the bundle rides with the real path. (Written as "NOTHING CALLS
     * THIS YET" before that; corrected 2026-09-03.)
     *
     * <p><b>Why the map exists, stated so it survives the day it stops being needed.</b> A scope
     * identifier is a ONE-WAY hash of the identifier it came from ({@link Derivation}), so the
     * source cannot be recovered from the path. Today's guardrail override rows are keyed by the
     * OLD organisation identifier, so a path alone cannot find them. The map is a MIGRATION
     * ARTIFACT: when that table is re-keyed to scopes it is deleted outright and the path is
     * untouched, which is what a transitional thing should look like.
     *
     * <p>That is also why the source does NOT go on {@link ScopeRef}. That record is the
     * authorization decision's domain type with twelve construction sites; putting a transitional
     * fact into it would mean touching them twice, once to add it and once to take it out.
     *
     * <p><b>The naming hazard.</b> {@link ScopePath#tenantId()} returns the tenant's SCOPE
     * identifier, which is correct in its own world and wrong for any lookup keyed by the old
     * organisation identifier. The two identifier spaces share a name, so a caller wanting the
     * organisation reads {@link Sourced#sources()}, never {@code tenantId()}.
     *
     * <p>The map is built by hashing the credential's candidate sources and matching them against
     * the loaded path, so an entry appears only where the derivation actually agrees with what is
     * stored. The platform root has no source and is deliberately absent.
     */
    public record Sourced(ScopePath path, Map<UUID, UUID> sources) { }

    @Transactional(readOnly = true)
    public Optional<Sourced> loadCredentialPath(UUID scopeId, UUID appId, UUID orgId) {
        Optional<ScopePath> path = loadPath(scopeId);
        if (path.isEmpty()) {
            return Optional.empty();
        }
        Map<UUID, UUID> sources = new java.util.LinkedHashMap<>(2);
        if (appId != null) {
            putIfOnPath(sources, path.get(), Derivation.appScopeId(appId), appId);
        }
        if (orgId != null) {
            putIfOnPath(sources, path.get(), Derivation.orgScopeId(orgId), orgId);
        }
        return Optional.of(new Sourced(path.get(), Map.copyOf(sources)));
    }

    private static void putIfOnPath(Map<UUID, UUID> into, ScopePath path, UUID derived, UUID source) {
        if (path.contains(derived)) {
            into.put(derived, source);
        }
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

    /** The authoring surface's grant row (Arc A): the domain Grant plus its row identity. */
    public record GrantRow(UUID id, UUID principalId, UUID scopeId, Role role,
                           Instant expiresAt, UUID grantedBy, Instant createdAt) { }

    /** Unrevoked grants AT one scope - the grants panel's read. Expiry is shown, not filtered:
     *  an expired-but-unrevoked grant is a fact the UI should surface, not hide. */
    @Transactional(readOnly = true)
    public List<GrantRow> grantsAtScope(UUID scopeId) {
        return grants.findByScopeIdAndRevokedAtIsNull(scopeId).stream().map(CoreStore::toRow).toList();
    }

    /** One grant row by id, revoked or not - revocation authorization needs its scope and role. */
    @Transactional(readOnly = true)
    public Optional<GrantRow> findGrant(UUID grantId) {
        return grants.findById(grantId).map(CoreStore::toRow);
    }

    private static GrantRow toRow(GrantEntity e) {
        return new GrantRow(e.getId(), e.getPrincipalId(), e.getScopeId(), Role.valueOf(e.getRole()),
                e.getExpiresAt(), e.getGrantedBy(), e.getCreatedAt());
    }

    // -- policy values (Arc B) -----------------------------------------------------------

    /** A stored policy value plus its row facts - what the authoring surface lists. */
    public record PolicyRow(dev.pointsman.gateway.core.policy.PolicyValue policy,
                            Instant createdAt, UUID createdBy) { }

    /**
     * One value per (scope, subject, key) - app wall here, partial-index backstop on
     * PostgreSQL (V38; H2 builds from the entity and never sees the partial indexes, the V24
     * pattern). An edit is delete-then-create, matching grants' revoke-then-grant honesty.
     */
    @Transactional
    public UUID createPolicyValue(dev.pointsman.gateway.core.policy.PolicyValue policy,
                                  UUID createdBy, Instant at) {
        boolean taken = policyValues.findByScopeId(policy.scopeId()).stream()
                .map(PolicyValueEntity::toDomain)
                .anyMatch(existing -> existing.key() == policy.key()
                        && existing.subjectKind() == policy.subjectKind()
                        && java.util.Objects.equals(existing.subjectId(), policy.subjectId()));
        if (taken) {
            throw new IllegalStateException("a value for this key already exists for this "
                    + "subject at this scope - edits are delete-then-create, which keeps the "
                    + "audit trail honest");
        }
        PolicyValueEntity row = PolicyValueEntity.fromDomain(policy, createdBy, at);
        policyValues.save(row);
        return row.getId();
    }

    @Transactional(readOnly = true)
    public List<PolicyRow> policiesAt(UUID scopeId) {
        return policyValues.findByScopeId(scopeId).stream().map(CoreStore::toPolicyRow).toList();
    }

    /** Only the requested subject/key on the path; avoids loading unrelated credential policies. */
    @Transactional(readOnly = true)
    public List<PolicyRow> policiesOnSubject(List<UUID> scopes, String key, String kind, UUID subject) {
        return policyValues.forSubject(scopes,key,kind,subject).stream().map(CoreStore::toPolicyRow).toList();
    }

    /** Every row on the given scopes - the preview's one read for a whole path. */
    @Transactional(readOnly = true)
    public List<PolicyRow> policiesOn(List<UUID> scopeIds) {
        return policyValues.findByScopeIdIn(scopeIds).stream().map(CoreStore::toPolicyRow).toList();
    }

    @Transactional(readOnly = true)
    public Optional<PolicyRow> findPolicyValue(UUID id) {
        return policyValues.findById(id).map(CoreStore::toPolicyRow);
    }

    @Transactional
    public void deletePolicyValue(UUID id) {
        PolicyValueEntity row = policyValues.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("policy value does not exist: " + id));
        policyValues.delete(row);
    }

    private static PolicyRow toPolicyRow(PolicyValueEntity e) {
        return new PolicyRow(e.toDomain(), e.getCreatedAt(), e.getCreatedBy());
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
