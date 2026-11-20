-- P5c: per-organization guardrail overrides (RESTRICT-ONLY under the global floor). A row can
-- only make a rule STRICTER than the global baseline (enforced at RESOLVE time by the clamp, not
-- merely at write) — a tenant can never disable a globally-enforced rule or loosen a cap.
-- EMPTY TABLE = no tenant overrides anywhere = exactly P5b's global behavior.
CREATE TABLE guardrail_tenant_settings (
    org_id     UUID        NOT NULL,
    rule_key   TEXT        NOT NULL,
    enabled    BOOLEAN     NOT NULL,
    mode       TEXT        NOT NULL,          -- enforce | monitor
    params     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (org_id, rule_key)
);
