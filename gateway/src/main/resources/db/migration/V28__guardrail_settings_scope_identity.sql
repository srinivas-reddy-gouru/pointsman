-- ----------------------------------------------------------------------------
-- V28 - a settings row's identity IS its scope.
--
-- This is the re-key V27 explicitly deferred ("a later slice with its own
-- migration and its own obligation"). The old key (org_id, rule_key) could hold
-- exactly one row per organisation per rule, which is why guardrail policy
-- stopped at the organisation: a group row had nowhere to live. Keyed by
-- (scope_id, rule_key), one organisation can hold its TENANT row and each of
-- its workspaces' GROUP rows for the same rule, side by side.
--
-- scope_id becomes NOT NULL: the V27 backfill filled every existing row and
-- every writer since sets it at construction, so the "countable gap" era - a
-- nullable column an untaught writer could leave empty - ends here. A row
-- without a scope is no longer a measurable anomaly; it is UNREPRESENTABLE.
--
-- org_id STAYS, as data rather than identity: it is the tenant boundary the
-- authorization checks and the audit trail speak in, and for a GROUP row it
-- names the organisation the workspace belongs to.
-- ----------------------------------------------------------------------------

ALTER TABLE guardrail_tenant_settings ALTER COLUMN scope_id SET NOT NULL;
ALTER TABLE guardrail_tenant_settings DROP CONSTRAINT guardrail_tenant_settings_pkey;
ALTER TABLE guardrail_tenant_settings ADD PRIMARY KEY (scope_id, rule_key);

COMMENT ON COLUMN guardrail_tenant_settings.scope_id IS
    'The row''s identity (V28): the scope this override applies at - '
    'Derivation.orgScopeId(org_id) for a tenant row, Derivation.appScopeId(app) '
    'for a workspace''s group row. The resolver''s path walk finds rows by this key.';
