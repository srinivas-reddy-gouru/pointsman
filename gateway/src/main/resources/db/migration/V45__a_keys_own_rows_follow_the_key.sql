-- V45 - a key's OWN rows follow the key, not its home.
--
-- WHAT WAS WRONG. Since the key door (scope_id at issuance), a key could home at an authored
-- scope below its chain mirror, and V31's writer put the key's OWN limit rules - and V39's its
-- OWN allow-list row - at COALESCE(scope_id, <derived>), i.e. at that deep home. Under the
-- shipped default (pointsman.datapath.tree.enabled=false) the walked path derives from the
-- chain and never visits an authored home, so a deep-homed key's own rate limit enforced
-- NOWHERE while both read surfaces said it applied. Four readings are in the findings file.
--
-- THE RULING. Where a key is homed decides which INHERITED rules reach it. Its own limits are
-- facts about the key and attach at its DERIVED chain mirror (the app's group, else the org's
-- tenant, else the platform root), which is on the derived path by definition and on the
-- stored path because of what the key door admits (org door: inside the org's subtree; app
-- door: inside the app's group). The Java writer (CoreProjector.projectKeyLimits and
-- projectKeyAllow) now writes there unconditionally; this migration moves the rows that were
-- written before it did.
--
-- WHY THIS IS NEARLY FREE. V26 backfilled api_keys.scope_id AS this very derivation, so for
-- every key issued before the key door the home and the mirror are the same scope and this
-- statement changes nothing. Only keys issued with an explicit deeper scope_id move - one row
-- in the development database when this landed, none in any release.
--
-- SAME ROWS, SAME IDS. Only scope_id changes; the rule ids are md5('limit:key:<kind>:<id>')
-- and the policy row id md5('policy:allowed_models:credential:<id>'), so a later rewrite by
-- the Java path updates in place. IDEMPOTENT: re-running moves nothing.

UPDATE limit_rules r
SET scope_id = CASE
        WHEN k.app_id IS NOT NULL THEN CAST(md5('scope:app:' || k.app_id::text) AS uuid)
        WHEN k.org_id IS NOT NULL THEN CAST(md5('scope:org:' || k.org_id::text) AS uuid)
        ELSE CAST(md5('illg:platform-root') AS uuid)
    END
FROM api_keys k
WHERE r.id IN (CAST(md5('limit:key:rpm:' || k.id::text) AS uuid),
               CAST(md5('limit:key:tpm:' || k.id::text) AS uuid),
               CAST(md5('limit:key:budget:' || k.id::text) AS uuid))
  AND r.scope_id <> CASE
        WHEN k.app_id IS NOT NULL THEN CAST(md5('scope:app:' || k.app_id::text) AS uuid)
        WHEN k.org_id IS NOT NULL THEN CAST(md5('scope:org:' || k.org_id::text) AS uuid)
        ELSE CAST(md5('illg:platform-root') AS uuid)
    END;

UPDATE policy_value p
SET scope_id = CASE
        WHEN k.app_id IS NOT NULL THEN CAST(md5('scope:app:' || k.app_id::text) AS uuid)
        WHEN k.org_id IS NOT NULL THEN CAST(md5('scope:org:' || k.org_id::text) AS uuid)
        ELSE CAST(md5('illg:platform-root') AS uuid)
    END
FROM api_keys k
WHERE p.id = CAST(md5('policy:allowed_models:credential:' || k.id::text) AS uuid)
  AND p.scope_id <> CASE
        WHEN k.app_id IS NOT NULL THEN CAST(md5('scope:app:' || k.app_id::text) AS uuid)
        WHEN k.org_id IS NOT NULL THEN CAST(md5('scope:org:' || k.org_id::text) AS uuid)
        ELSE CAST(md5('illg:platform-root') AS uuid)
    END;
