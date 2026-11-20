-- P5b: guardrail rules become DB-truth for their CHEAP facets (enabled / mode /
-- numeric caps / PII action+types / allowed-models list). Global/operator scope,
-- ADMIN-only. The per-tenant override layer (P5c) will merge OVER this snapshot.
--
-- EMPTY TABLE = every rule falls back to its boot *Properties default: a fresh
-- install behaves exactly as today. The DB OVERRIDES, it never REQUIRES.
-- Compiled-regex facets (blocked-pattern / response-blocked-pattern patterns)
-- stay boot-config and are NOT represented here.
CREATE TABLE guardrail_settings (
    rule_key   TEXT PRIMARY KEY,
    enabled    BOOLEAN     NOT NULL,
    mode       TEXT        NOT NULL,          -- enforce | monitor
    params     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
