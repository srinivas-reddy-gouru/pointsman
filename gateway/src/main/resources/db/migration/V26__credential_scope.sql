-- ----------------------------------------------------------------------------
-- V26 - the first step of the data-plane scope model: a credential gains a
-- pointer to its place in the scope tree.
--
-- Design: docs/project/design/platform/data-plane-scope.md. Deliberately scoped to the SCOPE
-- ALONE - the owner principal and per-principal policy come later, and they
-- need an identity ruling this step does not.
--
-- NOTHING READS THIS COLUMN. No resolution change, no request-context change,
-- no behaviour. It exists so that a later slice can hand the request a PATH
-- instead of three loose identifiers.
--
--   old (already on the row)              new
--   app_id present                        the app's GROUP scope
--   else org_id present                   the org's TENANT scope
--   else                                  the PLATFORM root
--
-- user_id is deliberately NOT consulted. A key attributed to a user still
-- resolves to its application or organisation scope, because a principal is NOT
-- IN THE TREE: membership is many-to-many, containment is not. Per-principal
-- policy arrives later as a SUBJECT on a policy value, not as a level of the
-- hierarchy. Threading user_id in here would rebuild the shape that ruling
-- rejected.
--
-- The scopes these point at ALREADY EXIST: V25 created a tenant scope per
-- organisation and a group scope per app, with these same md5 seeds. This
-- migration therefore introduces no new scope rows and can be read as a pure
-- backfill of a derived pointer.
--
-- TWIN SOURCE. The expression below is the SQL half; Derivation.credentialScopeId
-- is the Java half, and CredentialScopeDerivationTest compares this migration's
-- WRITTEN ROWS against that method's output - not against a restatement of the
-- formula. That cross-engine comparison is the only thing that has ever caught
-- drift here, twice, because everything inside one language moves together and
-- stays self-consistent while being wrong.
-- ----------------------------------------------------------------------------

ALTER TABLE api_keys ADD COLUMN IF NOT EXISTS scope_id uuid;

-- Backfill with the SAME expression, and only the same expression.
UPDATE api_keys
SET scope_id = CASE
        WHEN app_id IS NOT NULL THEN CAST(md5('scope:app:' || app_id::text) AS uuid)
        WHEN org_id IS NOT NULL THEN CAST(md5('scope:org:' || org_id::text) AS uuid)
        ELSE CAST(md5('illg:platform-root') AS uuid)
    END
WHERE scope_id IS NULL;

-- Nullable on purpose: a row written by a path that has not yet been taught to
-- set it must not fail. The dual-write listener sets it going forward, and the
-- column staying nullable is what keeps a missed writer a MEASURABLE gap rather
-- than a broken insert. Deliberately NO foreign key to scopes for the same
-- reason - an unprojected org would turn a key write into a failure, and this
-- step is additive by construction.
COMMENT ON COLUMN api_keys.scope_id IS
    'The credential''s place in the scope tree (V26). Derived from app_id/org_id '
    'by Derivation.credentialScopeId; user_id deliberately not consulted, because '
    'a principal is not in the tree. Nothing reads this column yet.';
