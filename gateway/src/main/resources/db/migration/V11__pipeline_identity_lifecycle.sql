-- V11: Pipeline Spine ① — scope-chain allow policies (S2) + model lifecycle/capability record.
-- Spec: docs/project/record/pipeline-requirements.md (S2 + Model Record implementation bindings, re-bound from
-- V10 → V11 on 2026-07-05; V10 is the OTel slice's usage_events trace_id).
--
-- Postgres-only SQL by estate convention: the H2 fast suite runs Hibernate create-drop with
-- Flyway OFF; FlywayValidateBootTest proves this file on real Postgres under ddl-auto: validate.

-- ── S2: the four-level scope chain authors EXPLICIT(set) | INHERIT at every level ─────────────
-- "All models" is explicit policy, never an empty list (REQ-S2-04): the column default INHERIT
-- plus the admin-service rejection of empty EXPLICIT sets means no code path can read ∅ as ∞.

ALTER TABLE organizations ADD COLUMN allowed_models TEXT[];
ALTER TABLE organizations ADD COLUMN allow_policy TEXT NOT NULL DEFAULT 'INHERIT';
ALTER TABLE organizations ADD CONSTRAINT chk_org_allow_policy
    CHECK (allow_policy IN ('EXPLICIT', 'INHERIT'));

ALTER TABLE apps ADD COLUMN allowed_models TEXT[];
ALTER TABLE apps ADD COLUMN allow_policy TEXT NOT NULL DEFAULT 'INHERIT';
ALTER TABLE apps ADD CONSTRAINT chk_app_allow_policy
    CHECK (allow_policy IN ('EXPLICIT', 'INHERIT'));

ALTER TABLE users ADD COLUMN allowed_models TEXT[];
ALTER TABLE users ADD COLUMN allow_policy TEXT NOT NULL DEFAULT 'INHERIT';
ALTER TABLE users ADD CONSTRAINT chk_user_allow_policy
    CHECK (allow_policy IN ('EXPLICIT', 'INHERIT'));

-- api_keys already carries allowed_models TEXT[] (V1); it gains the policy discriminator and the
-- per-key default model (the most-specific default in the chain, used by the blank flow).
ALTER TABLE api_keys ADD COLUMN allow_policy TEXT NOT NULL DEFAULT 'INHERIT';
ALTER TABLE api_keys ADD COLUMN default_model TEXT;
ALTER TABLE api_keys ADD CONSTRAINT chk_key_allow_policy
    CHECK (allow_policy IN ('EXPLICIT', 'INHERIT'));

-- Per-key resolution/lifecycle policy overrides (the config section's "per-key overrides" — the
-- S2/S3 DDL bindings omitted storage for them; these three nullable columns are the minimal
-- reconciliation, flagged in the slice checkpoint). NULL = use the global illg.resolution.* /
-- illg.lifecycle.* defaults; a value overrides for THIS key only (a legacy-migration key can be
-- permissive while production keys stay strict — design §5).
ALTER TABLE api_keys ADD COLUMN resolution_unknown_model TEXT;
ALTER TABLE api_keys ADD COLUMN resolution_on_denied TEXT;
ALTER TABLE api_keys ADD COLUMN successor_inherits_allowlist BOOLEAN;
ALTER TABLE api_keys ADD CONSTRAINT chk_key_unknown_model
    CHECK (resolution_unknown_model IS NULL
           OR resolution_unknown_model IN ('reject', 'resolve-only', 'fallback-to-allowed'));
ALTER TABLE api_keys ADD CONSTRAINT chk_key_on_denied
    CHECK (resolution_on_denied IS NULL OR resolution_on_denied IN ('reject', 'substitute'));

-- D-S2-2 (ruled): existing rows migrate to preserve current behavior with zero surprise —
-- a populated allow-list was a real restriction (becomes EXPLICIT); null/empty meant "all"
-- (stays INHERIT, the explicit all-models sentinel at the root). This backfill IS the migration
-- of the old "empty = all" semantics into policy that no code path can misread.
UPDATE api_keys
SET    allow_policy = 'EXPLICIT'
WHERE  allowed_models IS NOT NULL AND cardinality(allowed_models) > 0;

-- ── Model Record: lifecycle is registry state, never allow-list state (invariant 7) ───────────

ALTER TABLE models ADD COLUMN lifecycle TEXT NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE models ADD CONSTRAINT chk_models_lifecycle
    CHECK (lifecycle IN ('ACTIVE', 'LEGACY', 'DEPRECATED', 'RETIRED'));

-- Drives the countdown alerts; required (write-time, REQ-REG-04) when lifecycle=DEPRECATED.
ALTER TABLE models ADD COLUMN retirement_date TIMESTAMPTZ;

-- The LIFECYCLE edge (fires at resolution, one hop, admin-authored, may inherit allow-list
-- membership) — distinct from the existing fallback_model AVAILABILITY edge (fires at failure,
-- never inherits). REQ-REG-01: no code path reads one as the other.
ALTER TABLE models ADD COLUMN successor_model TEXT;

-- Similarity grouping for fallback ordering; admin-authored, backfilled by heuristic below.
ALTER TABLE models ADD COLUMN family TEXT;

-- The closed capability schema's version (REQ-REG-02): the JSONB column stays the storage;
-- its accepted key set is versioned and enforced in RegistryAdminService, not by DB constraint.
ALTER TABLE models ADD COLUMN capability_schema_version INT NOT NULL DEFAULT 1;

-- Backfills. deprecated_at was the old soft signal → the DEPRECATED lifecycle state.
UPDATE models SET lifecycle = 'DEPRECATED' WHERE deprecated_at IS NOT NULL;

-- family: prefix heuristic — strip trailing "-<digits>" version segments (claude-haiku-4-5 →
-- claude-haiku; gpt-4o-mini and llama3.2 are untouched: their tails are not pure version digits).
-- Heuristic rows are for admin review (the hygiene report lists them); admin writes overwrite.
UPDATE models
SET    family = regexp_replace(model_id, '(-[0-9]+([.-][0-9]+)*)$', '')
WHERE  family IS NULL;
