-- ─────────────────────────────────────────────────────────────────────────────
-- V1 — Identity & API keys (greenfield).
--
-- The 4-level hierarchy organizations → apps → users → api_keys. Every parent FK on a
-- key is NULLABLE on purpose: a key may hang off a user, off an app directly (service
-- account), off an org, or off nothing (standalone single-user / self-host). The same
-- enforcement path handles all four — a null parent simply means "that scope doesn't apply".
--
-- Limit columns (rpm/tpm/max_budget/concurrency) live on every limit-bearing entity because
-- limits are shared across all of an entity's children; per-key columns are OPTIONAL overrides.
-- This migration is NOT yet executed (spring.flyway.enabled=false) — it is the schema-of-record
-- that the cutover (ddl-auto: validate) will validate the JPA mappings against.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE TABLE organizations (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name              TEXT NOT NULL,
    rpm_limit         INTEGER,
    tpm_limit         INTEGER,
    max_budget        NUMERIC(18, 6),
    budget_window     TEXT,                              -- DAILY | WEEKLY | MONTHLY
    concurrency_limit INTEGER,
    status            TEXT NOT NULL DEFAULT 'ACTIVE',    -- ACTIVE | SUSPENDED
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE apps (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    org_id            UUID REFERENCES organizations(id) ON DELETE RESTRICT,
    name              TEXT NOT NULL,
    rpm_limit         INTEGER,
    tpm_limit         INTEGER,
    max_budget        NUMERIC(18, 6),
    budget_window     TEXT,
    concurrency_limit INTEGER,
    status            TEXT NOT NULL DEFAULT 'ACTIVE',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_apps_org ON apps(org_id);

CREATE TABLE users (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    org_id            UUID REFERENCES organizations(id) ON DELETE RESTRICT,
    app_id            UUID REFERENCES apps(id) ON DELETE RESTRICT,
    email             TEXT,
    rpm_limit         INTEGER,
    tpm_limit         INTEGER,
    max_budget        NUMERIC(18, 6),
    budget_window     TEXT,
    concurrency_limit INTEGER,
    status            TEXT NOT NULL DEFAULT 'ACTIVE',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_users_org ON users(org_id);
CREATE INDEX idx_users_app ON users(app_id);

-- Parent FKs below are ON DELETE RESTRICT: deleting an org/app/user with live keys is blocked, so a
-- key can never silently lose its parent scope (and the limits that come with it). Revoke/reassign first.
CREATE TABLE api_keys (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    key_hash          TEXT NOT NULL UNIQUE,              -- SHA-256(raw key); raw is never stored
    key_prefix        TEXT,                              -- first 8 chars, for display/logs only
    label             TEXT,                              -- operator-facing display name; no engine surface
    status            TEXT NOT NULL DEFAULT 'ACTIVE',    -- ACTIVE | SUSPENDED | REVOKED | EXPIRED
    user_id           UUID REFERENCES users(id) ON DELETE RESTRICT,
    app_id            UUID REFERENCES apps(id) ON DELETE RESTRICT,
    org_id            UUID REFERENCES organizations(id) ON DELETE RESTRICT,
    rpm_limit         INTEGER,                           -- optional per-key overrides (null = inherit)
    tpm_limit         INTEGER,
    max_budget        NUMERIC(18, 6),
    concurrency_limit INTEGER,
    model_limits      JSONB,                             -- {"gpt-4":{"rpm":80,"tpm":20000}}
    allowed_models    TEXT[],                            -- null/empty = all models allowed
    expires_at        TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at      TIMESTAMPTZ
);
CREATE INDEX idx_api_keys_org  ON api_keys(org_id);
CREATE INDEX idx_api_keys_user ON api_keys(user_id);
CREATE INDEX idx_api_keys_app  ON api_keys(app_id);

-- Control-plane admin accounts (renamed from the legacy `users`-as-admin table to free `users`
-- for the limit-bearing entity above). Human logins, bcrypt-hashed.
CREATE TABLE admin_accounts (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    username      TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    role          TEXT NOT NULL,                         -- ADMIN | TENANT_ADMIN | VIEWER
    org_id        UUID,                                  -- org scope (null = global ADMIN)
    enabled       BOOLEAN NOT NULL DEFAULT true,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
