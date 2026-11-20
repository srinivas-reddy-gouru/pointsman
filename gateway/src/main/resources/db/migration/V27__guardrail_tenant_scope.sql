-- ----------------------------------------------------------------------------
-- V27 - guardrail tenant settings rows gain a scope.
--
-- The table is keyed by (org_id, rule_key), so a GROUP cannot have its own row.
-- That is precisely why guardrail policy stops at the organisation. This column
-- makes a group-scoped row EXPRESSIBLE. Nothing creates one yet, and NOTHING
-- READS the column: the resolver still looks rows up by org_id exactly as before.
--
-- The backfill uses the SAME derivation as V26's credential column - one seed
-- rule, one meaning of "the scope this belongs to" - so a settings row and a
-- credential in the same organisation name the same scope.
--
-- NULLABLE, and NO foreign key to scopes, both for V26's reason: a writer that
-- has not been taught to set it must leave a MEASURABLE gap rather than a broken
-- insert. The gap is countable later; a failed write is not.
--
-- The primary key is UNCHANGED. Re-keying the table to scopes is a later slice
-- with its own migration and its own obligation, and doing it here would drag a
-- lookup change into a step whose whole value is that it changes nothing.
-- ----------------------------------------------------------------------------

ALTER TABLE guardrail_tenant_settings ADD COLUMN IF NOT EXISTS scope_id uuid;

UPDATE guardrail_tenant_settings
SET scope_id = CAST(md5('scope:org:' || org_id::text) AS uuid)
WHERE scope_id IS NULL;

COMMENT ON COLUMN guardrail_tenant_settings.scope_id IS
    'The scope this row belongs to (V27), derived from org_id by '
    'Derivation.orgScopeId. Nothing reads it yet; the resolver still looks up by '
    'org_id. Exists so a group-scoped row becomes expressible.';
