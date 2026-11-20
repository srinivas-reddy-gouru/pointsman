-- ----------------------------------------------------------------------------
-- V29 - the allowed-models guardrail rule retires; the identity allow-set is
-- the ONE mechanism deciding model access.
--
-- The rule was the weaker twin on every audited axis: it ran after admission
-- and after budget was reserved, checked the post-resolution model rather than
-- the requested one, could be disabled, could be skipped per request via the
-- override header, and the models endpoint never reflected it. The allow-set
-- decides at resolve time, before any spend, and cannot be skipped.
--
-- THIS DELETION LOOSENS: an organisation or workspace with an allowed-models
-- row has a restriction in force, and removing the rule removes it. So the
-- rows are NOT dropped silently - each configured row is copied into the
-- admin audit trail first, contents intact, so an operator can move the
-- restriction into the identity allow-set where it belongs. A fresh install
-- has no rows and this is a no-op.
-- ----------------------------------------------------------------------------

INSERT INTO admin_audit_events (occurred_at, actor, action, target_type, target_id, detail)
SELECT now(), 'system', 'guardrail.rule_retired', 'GUARDRAIL_RULE', 'allowed-models',
       jsonb_build_object('table', 'guardrail_settings',
                          'enabled', enabled, 'mode', mode, 'params', params,
                          'moved_to', 'identity allow-set (org/app/user/key allow policies)')
FROM guardrail_settings WHERE rule_key = 'allowed-models';

INSERT INTO admin_audit_events (occurred_at, actor, action, target_type, target_id, detail)
SELECT now(), 'system', 'guardrail.rule_retired', 'GUARDRAIL_RULE', 'allowed-models',
       jsonb_build_object('table', 'guardrail_tenant_settings',
                          'org_id', org_id::text, 'scope_id', scope_id::text,
                          'enabled', enabled, 'mode', mode, 'params', params,
                          'moved_to', 'identity allow-set (org/app/user/key allow policies)')
FROM guardrail_tenant_settings WHERE rule_key = 'allowed-models';

DELETE FROM guardrail_settings        WHERE rule_key = 'allowed-models';
DELETE FROM guardrail_tenant_settings WHERE rule_key = 'allowed-models';
