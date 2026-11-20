-- ----------------------------------------------------------------------------
-- V39 - the allow-list columns project into policy_value (Arc D step 1: the
-- identity-projection shape applied to the allow-list). The new representation
-- is filled in and left alone. NOTHING READS THE ROWS; the four-level
-- EffectiveAllowSetCalculator still decides every request.
--
-- WHAT PROJECTS, and the honest interim taken and said: the ORG and APP
-- levels become SCOPE rows at their derived scopes; the KEY level becomes a
-- CREDENTIAL row at the key's own scope (V26). The USER level DOES NOT
-- PROJECT - deliberately, not an oversight: a per-user row is a PRINCIPAL
-- subject, PRINCIPAL means principals.id by the identity ruling, and users
-- are not projected into principals yet. The shadow folds the user level in
-- from the users row as a computed contribution, so both sides agree for
-- every configuration that exists today; the stored PRINCIPAL rows arrive
-- with the users projection, whichever slice lands it.
--
-- INHERIT projects as NOTHING - absence is "no opinion", the composition
-- identity, exactly as the calculator treats it. An EXPLICIT level with an
-- empty array also projects as nothing (guarded by cardinality > 0): V11
-- refuses authoring that shape, and policy_value makes it unrepresentable -
-- deny-all-by-empty-list must not enter through a side door.
--
-- value serializes as a SORTED, COMPACT JSON array (to_json over an ordered
-- ARRAY), byte-identical to the Java side's Jackson-over-TreeSet spelling -
-- one set, one stored spelling, whichever engine wrote it. The cross-engine
-- pin (AllowPolicyProjectionTest) holds both writers to it, because this is
-- the FOURTH twin-source derivation in this project and the previous three
-- all drifted in ways only a cross-engine comparison caught.
--
-- IDEMPOTENT by deterministic ids (md5 of 'policy:allowed_models:scope:<id>'
-- / 'policy:allowed_models:credential:<id>', the Derivation idiom) +
-- ON CONFLICT DO NOTHING.
--
-- The JOIN against scopes is the FK's chaperone: policy_value.scope_id
-- references scopes(id), so a level whose scope row is missing would break
-- the insert. Every org and app is projected (V25 + the dual-write listener)
-- so the join drops nothing today; if that ever stops being true the pin's
-- count assertion is what says so, loudly, rather than this file guessing.
-- ----------------------------------------------------------------------------

-- ── organisations: SCOPE rows at the tenant scope ───────────────────────────

INSERT INTO policy_value (id, scope_id, subject_kind, subject_id, key, value, created_at)
SELECT CAST(md5('policy:allowed_models:scope:' || CAST(md5('scope:org:' || o.id::text) AS uuid)::text) AS uuid),
       s.id, 'SCOPE', NULL, 'allowed_models',
       (SELECT to_json(ARRAY(SELECT m FROM unnest(o.allowed_models) m ORDER BY m))::text),
       now()
FROM organizations o
JOIN scopes s ON s.id = CAST(md5('scope:org:' || o.id::text) AS uuid)
WHERE o.allow_policy = 'EXPLICIT' AND cardinality(o.allowed_models) > 0
ON CONFLICT (id) DO NOTHING;

-- ── apps: SCOPE rows at the group scope ─────────────────────────────────────

INSERT INTO policy_value (id, scope_id, subject_kind, subject_id, key, value, created_at)
SELECT CAST(md5('policy:allowed_models:scope:' || CAST(md5('scope:app:' || a.id::text) AS uuid)::text) AS uuid),
       s.id, 'SCOPE', NULL, 'allowed_models',
       (SELECT to_json(ARRAY(SELECT m FROM unnest(a.allowed_models) m ORDER BY m))::text),
       now()
FROM apps a
JOIN scopes s ON s.id = CAST(md5('scope:app:' || a.id::text) AS uuid)
WHERE a.allow_policy = 'EXPLICIT' AND cardinality(a.allowed_models) > 0
ON CONFLICT (id) DO NOTHING;

-- ── api_keys: CREDENTIAL rows at the key's own scope (V26) ──────────────────
-- COALESCE mirrors CoreProjector.projectKeyLimits: the column when present,
-- the V26 derivation when a pre-backfill row somehow lacks it.

INSERT INTO policy_value (id, scope_id, subject_kind, subject_id, key, value, created_at)
SELECT CAST(md5('policy:allowed_models:credential:' || k.id::text) AS uuid),
       s.id, 'CREDENTIAL', k.id, 'allowed_models',
       (SELECT to_json(ARRAY(SELECT m FROM unnest(k.allowed_models) m ORDER BY m))::text),
       now()
FROM api_keys k
JOIN scopes s ON s.id = COALESCE(k.scope_id,
       CASE WHEN k.app_id IS NOT NULL THEN CAST(md5('scope:app:' || k.app_id::text) AS uuid)
            WHEN k.org_id IS NOT NULL THEN CAST(md5('scope:org:' || k.org_id::text) AS uuid)
            ELSE CAST(md5('illg:platform-root') AS uuid) END)
WHERE k.allow_policy = 'EXPLICIT' AND cardinality(k.allowed_models) > 0
ON CONFLICT (id) DO NOTHING;
