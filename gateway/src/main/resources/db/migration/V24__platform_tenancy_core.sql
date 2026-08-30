-- ----------------------------------------------------------------------------
-- V24 - CORE-1b: storage for the platform tenancy core (docs/project/design/platform/design.md
-- Parts 1, 2, 5, 13). NOTHING READS THESE TABLES YET: no endpoint, no bean wired
-- into request handling. They exist so the core.store layer can be proven against
-- the real schema before anything depends on it.
--
-- Naming: "grants" (plural, matching organizations/apps/users) - the singular
-- GRANT is a reserved word in every SQL dialect this project touches.
--
-- The path column is IDENTIFIER-BASED, root-first ("<rootId>/<tenantId>/<groupId>"),
-- including the scope's own id as the last segment. Identifier paths are stable
-- under rename (a rename is routine and must not cascade); only a re-parent
-- rewrites them, and re-parenting is deliberately UNIMPLEMENTED in this slice.
--
-- Two constraints are PARTIAL UNIQUE INDEXES, which PostgreSQL enforces and the
-- H2 fast suite never sees (the test profile disables Flyway; H2 schemas come
-- from Hibernate ddl-auto, which cannot express partial indexes). They are
-- therefore ALSO enforced in application code in core.store, with tests proving
-- the application-level enforcement - the indexes are the backstop, never the
-- only wall. See CoreStoreTest.
-- ----------------------------------------------------------------------------

CREATE TABLE scopes (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    parent_id  UUID REFERENCES scopes(id) ON DELETE RESTRICT,  -- null only for the platform root
    kind       TEXT NOT NULL,                                  -- PLATFORM | TENANT | GROUP
    name       TEXT NOT NULL,
    slug       TEXT NOT NULL,
    path       TEXT NOT NULL,                                  -- id-based, root-first, includes self
    depth      INTEGER NOT NULL,                               -- 0 for the root
    status     TEXT NOT NULL DEFAULT 'ACTIVE',                 -- ACTIVE | SUSPENDED | DELETING
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_by UUID
);

COMMENT ON TABLE scopes IS
    'The scope tree (design Part 1): one self-referencing table for every node - platform root, '
    'tenants, groups. Every row in the system belongs to exactly one scope; every scope except '
    'the root belongs to exactly one tenant.';
COMMENT ON COLUMN scopes.path IS
    'Materialized ancestor path, id-based and root-first, including this scope''s own id. '
    'Maintained ONLY by core.store.CoreStore.createScope - no other writer exists. '
    'Turns ancestor lookup into one indexed read and tenant isolation into a prefix condition.';

-- siblings cannot collide (PG treats NULL parents as distinct, so root-level slug
-- uniqueness rides the single-root constraint below, not this index)
CREATE UNIQUE INDEX uq_scopes_parent_slug ON scopes(parent_id, slug);

-- prefix matching for ancestor lookup and tenant isolation (WHERE path LIKE 'root/tenant/%')
CREATE INDEX idx_scopes_path ON scopes(path text_pattern_ops);

-- at most one platform root, ever (partial unique: PostgreSQL-only, app-enforced too)
CREATE UNIQUE INDEX uq_scopes_single_platform ON scopes((1)) WHERE kind = 'PLATFORM';

CREATE TABLE principals (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    kind         TEXT NOT NULL,                                -- HUMAN | SERVICE
    tenant_id    UUID REFERENCES scopes(id) ON DELETE RESTRICT, -- null for platform staff
    display_name TEXT NOT NULL,
    email        TEXT,                                          -- humans only
    status       TEXT NOT NULL DEFAULT 'ACTIVE',                -- ACTIVE | SUSPENDED | DELETED
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE principals IS
    'Anything that can be granted a role or held responsible for an action (design Part 2). '
    'Service principals are first class; tenant_id is null only for platform staff.';

-- email is only meaningful within a tenant (partial: services have no email).
-- NOTE: PostgreSQL treats NULL tenant_id values as distinct, so two PLATFORM-STAFF
-- principals with the same email would NOT collide here - that case is enforced in
-- application code (core.store), like the other partial constraints.
CREATE UNIQUE INDEX uq_principals_tenant_email ON principals(tenant_id, email)
    WHERE email IS NOT NULL;

CREATE TABLE grants (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    principal_id UUID NOT NULL REFERENCES principals(id) ON DELETE RESTRICT,
    scope_id     UUID NOT NULL REFERENCES scopes(id) ON DELETE RESTRICT,
    role         TEXT NOT NULL,                                -- OWNER | ADMIN | DEVELOPER | VIEWER
    source       TEXT NOT NULL DEFAULT 'DIRECT',               -- DIRECT | IDP_GROUP | INHERITED_DEFAULT
    expires_at   TIMESTAMPTZ,
    granted_by   UUID,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at   TIMESTAMPTZ
);

COMMENT ON TABLE grants IS
    'The single authorization record (design Part 5): one principal holds one role at one scope. '
    'Revocation is a load-time filter; expiry is evaluated at decision time against an injected '
    'instant (core.authz.Authz). Roles are verbs, never nouns with a location in them.';

-- the hottest query in the system: every alive grant for this principal
CREATE INDEX idx_grants_principal ON grants(principal_id);

-- at most one alive grant per principal per scope; role changes are revoke-then-grant,
-- which preserves history (partial unique: PostgreSQL-only, app-enforced too)
CREATE UNIQUE INDEX uq_grants_alive ON grants(principal_id, scope_id)
    WHERE revoked_at IS NULL;
