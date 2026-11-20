-- ----------------------------------------------------------------------------
-- V31 - the old limit columns become limit rules (the identity-projection
-- shape applied to limits): the new representation is filled in and left
-- alone. NOTHING READS THE ROWS; the existing columns still decide everything.
--
-- WHAT PROJECTS: rpm_limit -> a rule counting REQUESTS over one ROLLING
-- minute; tpm_limit -> the same with TOKENS; max_budget -> a rule counting
-- COST over its configured budget_window (DAILY|WEEKLY|MONTHLY, stored as the
-- landing pad for exactly this shape - see BudgetReset). The enum's own doc
-- fixes the anchors: 00:00 UTC, Monday for weeks, the 1st for months. A null
-- budget_window projects as MONTHLY, the documented default; api_keys carry
-- no budget_window column, so a key's budget is MONTHLY too.
--
-- CONCURRENCY DOES NOT PROJECT, DELIBERATELY - not an oversight. It is a
-- gauge, not a counter: no window, released when a request finishes rather
-- than expiring. It stays exactly as it is, on its existing column.
--
-- THE HAZARD THIS FILE IS SHAPED AROUND: an absent limit must produce NO
-- rule, never a rule with a budget of zero. Today null-or-zero means "no
-- limit at this level" (RateLimiter.addScope skips limit <= 0); a zero-budget
-- rule would refuse everything - the difference between projecting nothing
-- and projecting a wall. Every SELECT therefore filters "> 0", and the domain
-- record independently refuses a non-positive budget at load.
--
-- WHERE USER AND KEY RULES ATTACH (they are not in the tree - a principal and
-- a credential have no scope of their own): a USER's rule attaches at their
-- organisation's scope (their counter follows the person across apps, exactly
-- as today's user=<id> counter does), falling back to their app's scope and
-- then the platform root when parents are absent - the Derivation
-- credentialScopeId precedent. It pins applies_when {"principal": <id>} and
-- counts by principal. A KEY's rule attaches at the key's OWN scope (V26),
-- pins {"credential": <id>} and counts by credential.
--
-- IDEMPOTENT by deterministic ids (md5 of 'limit:<level>:<kind>:<row id>',
-- the Derivation idiom) + ON CONFLICT DO NOTHING: running it again inserts
-- the same ids and changes nothing.
--
-- The current engine enforces every budget over one GLOBAL tumbling window
-- and ignores budget_window; these rules encode the CONFIGURED intent the
-- column has carried since V1. That gap belongs to the flip step, stated here
-- so it is reconciled then rather than discovered later.
-- ----------------------------------------------------------------------------

-- ── organisations: tenant scope, shared counter ─────────────────────────────

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:org:rpm:' || o.id::text) AS uuid),
       CAST(md5('scope:org:' || o.id::text) AS uuid),
       '{}', '[]', 'REQUESTS', o.rpm_limit,
       'ROLLING', 1, 'MINUTE', NULL, NULL, NULL,
       'BLOCK', 'SCOPE', NULL
FROM organizations o
WHERE o.rpm_limit > 0
ON CONFLICT (id) DO NOTHING;

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:org:tpm:' || o.id::text) AS uuid),
       CAST(md5('scope:org:' || o.id::text) AS uuid),
       '{}', '[]', 'TOKENS', o.tpm_limit,
       'ROLLING', 1, 'MINUTE', NULL, NULL, NULL,
       'BLOCK', 'SCOPE', NULL
FROM organizations o
WHERE o.tpm_limit > 0
ON CONFLICT (id) DO NOTHING;

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:org:budget:' || o.id::text) AS uuid),
       CAST(md5('scope:org:' || o.id::text) AS uuid),
       '{}', '[]', 'COST', o.max_budget,
       'CALENDAR', 1,
       CASE o.budget_window WHEN 'DAILY' THEN 'DAY' WHEN 'WEEKLY' THEN 'WEEK' ELSE 'MONTH' END,
       'UTC', '00:00',
       CASE o.budget_window WHEN 'DAILY' THEN NULL ELSE 1 END,
       'BLOCK', 'SCOPE', NULL
FROM organizations o
WHERE o.max_budget > 0
ON CONFLICT (id) DO NOTHING;

-- ── applications: group scope, shared counter ───────────────────────────────

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:app:rpm:' || a.id::text) AS uuid),
       CAST(md5('scope:app:' || a.id::text) AS uuid),
       '{}', '[]', 'REQUESTS', a.rpm_limit,
       'ROLLING', 1, 'MINUTE', NULL, NULL, NULL,
       'BLOCK', 'SCOPE', NULL
FROM apps a
WHERE a.rpm_limit > 0
ON CONFLICT (id) DO NOTHING;

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:app:tpm:' || a.id::text) AS uuid),
       CAST(md5('scope:app:' || a.id::text) AS uuid),
       '{}', '[]', 'TOKENS', a.tpm_limit,
       'ROLLING', 1, 'MINUTE', NULL, NULL, NULL,
       'BLOCK', 'SCOPE', NULL
FROM apps a
WHERE a.tpm_limit > 0
ON CONFLICT (id) DO NOTHING;

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:app:budget:' || a.id::text) AS uuid),
       CAST(md5('scope:app:' || a.id::text) AS uuid),
       '{}', '[]', 'COST', a.max_budget,
       'CALENDAR', 1,
       CASE a.budget_window WHEN 'DAILY' THEN 'DAY' WHEN 'WEEKLY' THEN 'WEEK' ELSE 'MONTH' END,
       'UTC', '00:00',
       CASE a.budget_window WHEN 'DAILY' THEN NULL ELSE 1 END,
       'BLOCK', 'SCOPE', NULL
FROM apps a
WHERE a.max_budget > 0
ON CONFLICT (id) DO NOTHING;

-- ── users: a principal is not in the tree - attach at the organisation
--    (falling back app, then root), pin and count by the principal ───────────

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:user:rpm:' || u.id::text) AS uuid),
       CASE WHEN u.org_id IS NOT NULL THEN CAST(md5('scope:org:' || u.org_id::text) AS uuid)
            WHEN u.app_id IS NOT NULL THEN CAST(md5('scope:app:' || u.app_id::text) AS uuid)
            ELSE CAST(md5('illg:platform-root') AS uuid) END,
       '{"principal":"' || u.id::text || '"}', '["principal"]', 'REQUESTS', u.rpm_limit,
       'ROLLING', 1, 'MINUTE', NULL, NULL, NULL,
       'BLOCK', 'PRINCIPAL', NULL
FROM users u
WHERE u.rpm_limit > 0
ON CONFLICT (id) DO NOTHING;

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:user:tpm:' || u.id::text) AS uuid),
       CASE WHEN u.org_id IS NOT NULL THEN CAST(md5('scope:org:' || u.org_id::text) AS uuid)
            WHEN u.app_id IS NOT NULL THEN CAST(md5('scope:app:' || u.app_id::text) AS uuid)
            ELSE CAST(md5('illg:platform-root') AS uuid) END,
       '{"principal":"' || u.id::text || '"}', '["principal"]', 'TOKENS', u.tpm_limit,
       'ROLLING', 1, 'MINUTE', NULL, NULL, NULL,
       'BLOCK', 'PRINCIPAL', NULL
FROM users u
WHERE u.tpm_limit > 0
ON CONFLICT (id) DO NOTHING;

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:user:budget:' || u.id::text) AS uuid),
       CASE WHEN u.org_id IS NOT NULL THEN CAST(md5('scope:org:' || u.org_id::text) AS uuid)
            WHEN u.app_id IS NOT NULL THEN CAST(md5('scope:app:' || u.app_id::text) AS uuid)
            ELSE CAST(md5('illg:platform-root') AS uuid) END,
       '{"principal":"' || u.id::text || '"}', '["principal"]', 'COST', u.max_budget,
       'CALENDAR', 1,
       CASE u.budget_window WHEN 'DAILY' THEN 'DAY' WHEN 'WEEKLY' THEN 'WEEK' ELSE 'MONTH' END,
       'UTC', '00:00',
       CASE u.budget_window WHEN 'DAILY' THEN NULL ELSE 1 END,
       'BLOCK', 'PRINCIPAL', NULL
FROM users u
WHERE u.max_budget > 0
ON CONFLICT (id) DO NOTHING;

-- ── keys: attach at the credential's OWN scope (V26; recompute the same
--    expression where an untaught writer left the column null), pin and
--    count by the credential ──────────────────────────────────────────────────

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:key:rpm:' || k.id::text) AS uuid),
       COALESCE(k.scope_id, CASE
           WHEN k.app_id IS NOT NULL THEN CAST(md5('scope:app:' || k.app_id::text) AS uuid)
           WHEN k.org_id IS NOT NULL THEN CAST(md5('scope:org:' || k.org_id::text) AS uuid)
           ELSE CAST(md5('illg:platform-root') AS uuid) END),
       '{"credential":"' || k.id::text || '"}', '["credential"]', 'REQUESTS', k.rpm_limit,
       'ROLLING', 1, 'MINUTE', NULL, NULL, NULL,
       'BLOCK', 'CREDENTIAL', NULL
FROM api_keys k
WHERE k.rpm_limit > 0
ON CONFLICT (id) DO NOTHING;

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:key:tpm:' || k.id::text) AS uuid),
       COALESCE(k.scope_id, CASE
           WHEN k.app_id IS NOT NULL THEN CAST(md5('scope:app:' || k.app_id::text) AS uuid)
           WHEN k.org_id IS NOT NULL THEN CAST(md5('scope:org:' || k.org_id::text) AS uuid)
           ELSE CAST(md5('illg:platform-root') AS uuid) END),
       '{"credential":"' || k.id::text || '"}', '["credential"]', 'TOKENS', k.tpm_limit,
       'ROLLING', 1, 'MINUTE', NULL, NULL, NULL,
       'BLOCK', 'CREDENTIAL', NULL
FROM api_keys k
WHERE k.tpm_limit > 0
ON CONFLICT (id) DO NOTHING;

INSERT INTO limit_rules (id, scope_id, applies_when, count_by, amount, budget,
                         window_kind, window_count, window_unit,
                         anchor_zone, anchor_reset_time, anchor_day,
                         action, action_applies_to, action_duration_seconds)
SELECT CAST(md5('limit:key:budget:' || k.id::text) AS uuid),
       COALESCE(k.scope_id, CASE
           WHEN k.app_id IS NOT NULL THEN CAST(md5('scope:app:' || k.app_id::text) AS uuid)
           WHEN k.org_id IS NOT NULL THEN CAST(md5('scope:org:' || k.org_id::text) AS uuid)
           ELSE CAST(md5('illg:platform-root') AS uuid) END),
       '{"credential":"' || k.id::text || '"}', '["credential"]', 'COST', k.max_budget,
       'CALENDAR', 1, 'MONTH',   -- api_keys carry no budget_window column: the documented default
       'UTC', '00:00', 1,
       'BLOCK', 'CREDENTIAL', NULL
FROM api_keys k
WHERE k.max_budget > 0
ON CONFLICT (id) DO NOTHING;
