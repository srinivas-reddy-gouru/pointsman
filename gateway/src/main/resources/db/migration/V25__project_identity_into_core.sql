-- ----------------------------------------------------------------------------
-- V25 - CORE-2a: project the existing identity world into the tenancy core.
--
-- The projection is a HYPOTHESIS, not a fact. It claims that the old model's
-- roles mean what the new model's grants say below; CORE-2b's shadow comparator
-- exists to test that claim on live checks. A later disagreement is evidence
-- about a mapping here, to be read as such, not as a comparator bug.
--
--   old                                   new
--   (none)                                one PLATFORM root scope
--   organizations row                     TENANT scope under the root
--   apps row                              GROUP scope under its org's tenant
--   admin_accounts row                    HUMAN principal (same id, debuggable)
--   role ADMIN (org_id null)              OWNER at the root        <- hypothesis
--   role TENANT_ADMIN                     ADMIN at the org scope   <- hypothesis
--   role VIEWER                           VIEWER at the org scope  <- hypothesis
--   membership WORKSPACE_ADMIN            ADMIN at the app scope   <- hypothesis
--   membership MEMBER                     DEVELOPER at the app scope <- hypothesis
--
-- ADMIN -> OWNER (not ADMIN) at the root, chosen deliberately: the old global
-- ADMIN creates accounts and assigns their roles today, which IS delegation, so
-- OWNER is the faithful projection; ADMIN at the root would deny what they
-- demonstrably do.
--
-- Deterministic identifiers: scopes and grants derive their UUIDs from the
-- source rows (md5-based), principals REUSE the admin_accounts id. Re-running
-- recognises everything it already wrote (WHERE NOT EXISTS on the derived id),
-- so the migration is idempotent, and any projected row can be traced back to
-- its source by recomputing the id.
--
-- Paths are computed exactly as CoreStore.createScope computes them: parent
-- path, '/', own id, root-first, including self. ProjectionTest pins equality
-- against the application's own construction.
--
-- NOT projected, deliberately:
--   * users and api_keys: control plane authorization today involves only
--     organizations and workspaces; the user level is a data plane concern
--     that moves in a later arc.
--   * admin_accounts with role ADMIN but a non-null org_id, TENANT_ADMIN or
--     VIEWER rows with a null org_id, and memberships whose app lacks an
--     organization: unprojectable shapes, SKIPPED and counted (RAISE NOTICE),
--     never guessed at.
--
-- Runtime-created entities (most of the test suite creates accounts and orgs
-- during a run) are NOT covered by this one-time projection - that is why the
-- CORE-2b comparator has a NOT_COMPARABLE outcome.
-- ----------------------------------------------------------------------------

-- the single platform root, fixed derived id, exists on every installation
INSERT INTO scopes (id, parent_id, kind, name, slug, path, depth, status, created_at)
SELECT CAST(md5('illg:platform-root') AS uuid), NULL, 'PLATFORM', 'Platform', 'platform',
       CAST(CAST(md5('illg:platform-root') AS uuid) AS text), 0, 'ACTIVE', now()
WHERE NOT EXISTS (SELECT 1 FROM scopes WHERE kind = 'PLATFORM');

-- organizations -> TENANT scopes (slug: lowercased name, non-slug chars collapsed,
-- id-prefix suffix guarantees sibling uniqueness whatever the names contain)
INSERT INTO scopes (id, parent_id, kind, name, slug, path, depth, status, created_at)
SELECT CAST(md5('scope:org:' || o.id::text) AS uuid),
       r.id,
       'TENANT',
       o.name,
       trim(both '-' from regexp_replace(lower(o.name), '[^a-z0-9]+', '-', 'g'))
           || '-' || left(o.id::text, 8),
       r.path || '/' || CAST(md5('scope:org:' || o.id::text) AS uuid)::text,
       1,
       o.status,
       o.created_at
FROM organizations o
CROSS JOIN (SELECT id, path FROM scopes WHERE kind = 'PLATFORM') r
WHERE NOT EXISTS (SELECT 1 FROM scopes s WHERE s.id = CAST(md5('scope:org:' || o.id::text) AS uuid));

-- apps -> GROUP scopes under their organization's tenant scope
INSERT INTO scopes (id, parent_id, kind, name, slug, path, depth, status, created_at)
SELECT CAST(md5('scope:app:' || a.id::text) AS uuid),
       t.id,
       'GROUP',
       a.name,
       trim(both '-' from regexp_replace(lower(a.name), '[^a-z0-9]+', '-', 'g'))
           || '-' || left(a.id::text, 8),
       t.path || '/' || CAST(md5('scope:app:' || a.id::text) AS uuid)::text,
       2,
       a.status,
       a.created_at
FROM apps a
JOIN scopes t ON t.id = CAST(md5('scope:org:' || a.org_id::text) AS uuid)
WHERE a.org_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM scopes s WHERE s.id = CAST(md5('scope:app:' || a.id::text) AS uuid));

-- admin_accounts -> HUMAN principals (same id: maximally debuggable; accounts
-- carry no email; enabled=false projects to SUSPENDED)
INSERT INTO principals (id, kind, tenant_id, display_name, email, status, created_at)
SELECT ac.id, 'HUMAN',
       CASE WHEN ac.org_id IS NULL THEN NULL
            ELSE CAST(md5('scope:org:' || ac.org_id::text) AS uuid) END,
       ac.username, NULL,
       CASE WHEN ac.enabled THEN 'ACTIVE' ELSE 'SUSPENDED' END,
       ac.created_at
FROM admin_accounts ac
WHERE (ac.org_id IS NULL OR EXISTS
        (SELECT 1 FROM scopes s WHERE s.id = CAST(md5('scope:org:' || ac.org_id::text) AS uuid)))
  AND NOT EXISTS (SELECT 1 FROM principals p WHERE p.id = ac.id);

-- role ADMIN (org_id null) -> OWNER at the root (the deliberate choice above)
INSERT INTO grants (id, principal_id, scope_id, role, source, granted_by, created_at)
SELECT CAST(md5('grant:acct-role:' || ac.id::text) AS uuid), ac.id,
       (SELECT id FROM scopes WHERE kind = 'PLATFORM'), 'OWNER', 'DIRECT', NULL, ac.created_at
FROM admin_accounts ac
WHERE ac.role = 'ADMIN' AND ac.org_id IS NULL
  AND EXISTS (SELECT 1 FROM principals p WHERE p.id = ac.id)
  AND NOT EXISTS (SELECT 1 FROM grants g
                  WHERE g.id = CAST(md5('grant:acct-role:' || ac.id::text) AS uuid));

-- role TENANT_ADMIN -> ADMIN at the org scope; role VIEWER -> VIEWER there
INSERT INTO grants (id, principal_id, scope_id, role, source, granted_by, created_at)
SELECT CAST(md5('grant:acct-role:' || ac.id::text) AS uuid), ac.id,
       CAST(md5('scope:org:' || ac.org_id::text) AS uuid),
       CASE ac.role WHEN 'TENANT_ADMIN' THEN 'ADMIN' ELSE 'VIEWER' END,
       'DIRECT', NULL, ac.created_at
FROM admin_accounts ac
WHERE ac.role IN ('TENANT_ADMIN', 'VIEWER') AND ac.org_id IS NOT NULL
  AND EXISTS (SELECT 1 FROM scopes s WHERE s.id = CAST(md5('scope:org:' || ac.org_id::text) AS uuid))
  AND EXISTS (SELECT 1 FROM principals p WHERE p.id = ac.id)
  AND NOT EXISTS (SELECT 1 FROM grants g
                  WHERE g.id = CAST(md5('grant:acct-role:' || ac.id::text) AS uuid));

-- memberships -> grants at the app's GROUP scope (WORKSPACE_ADMIN -> ADMIN, MEMBER -> DEVELOPER)
INSERT INTO grants (id, principal_id, scope_id, role, source, granted_by, created_at)
SELECT CAST(md5('grant:membership:' || m.id::text) AS uuid), m.account_id,
       CAST(md5('scope:app:' || m.workspace_id::text) AS uuid),
       CASE m.workspace_role WHEN 'WORKSPACE_ADMIN' THEN 'ADMIN' ELSE 'DEVELOPER' END,
       'DIRECT', NULL, m.created_at
FROM workspace_memberships m
WHERE EXISTS (SELECT 1 FROM scopes s WHERE s.id = CAST(md5('scope:app:' || m.workspace_id::text) AS uuid))
  AND EXISTS (SELECT 1 FROM principals p WHERE p.id = m.account_id)
  AND NOT EXISTS (SELECT 1 FROM grants g
                  WHERE g.id = CAST(md5('grant:membership:' || m.id::text) AS uuid));

-- honest about what was skipped: counted, never guessed at
DO $$
DECLARE
    orphan_apps      integer;
    odd_admins       integer;
    orgless_scoped   integer;
    orphan_members   integer;
BEGIN
    SELECT count(*) INTO orphan_apps FROM apps a WHERE a.org_id IS NULL;
    SELECT count(*) INTO odd_admins FROM admin_accounts WHERE role = 'ADMIN' AND org_id IS NOT NULL;
    SELECT count(*) INTO orgless_scoped FROM admin_accounts
        WHERE role IN ('TENANT_ADMIN', 'VIEWER') AND org_id IS NULL;
    SELECT count(*) INTO orphan_members FROM workspace_memberships m
        WHERE NOT EXISTS (SELECT 1 FROM scopes s
                          WHERE s.id = CAST(md5('scope:app:' || m.workspace_id::text) AS uuid));
    RAISE NOTICE 'V25 projection skipped: % org-less apps, % org-scoped ADMIN accounts, % org-less scoped accounts, % orphaned memberships',
        orphan_apps, odd_admins, orgless_scoped, orphan_members;
END $$;
