-- providers — Phase 2 of the dynamic model registry (design §9): a provider becomes a DATABASE ROW.
-- adapter_type names how requests are served: 'openai_compatible' → the generic adapter
-- parameterized by this row (base_url + credential_ref + quirks); 'openai' | 'anthropic' | 'ollama'
-- → the existing code-backed beans. credential_ref is a REFERENCE (env:NAME) — never the secret.
-- Column types are reconciled against the RegistryProvider entity so ddl-auto: validate keeps booting.
CREATE TABLE providers (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name           TEXT NOT NULL UNIQUE,
    adapter_type   TEXT NOT NULL,               -- openai_compatible | openai | anthropic | ollama
    base_url       TEXT,                        -- null for code-backed adapters (they own their config)
    credential_ref TEXT,                        -- e.g. env:DEEPSEEK_API_KEY — a reference, never a secret
    quirks         JSONB NOT NULL DEFAULT '{}', -- the CLOSED per-vendor flag set (design §9)
    extra_headers  JSONB NOT NULL DEFAULT '{}',
    timeout_ms     INT,
    enabled        BOOLEAN NOT NULL DEFAULT true,
    probe_status   TEXT,                        -- last health-probe outcome (Phase 2 commit 4)
    probe_at       TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ── Backfill: every existing CODE provider becomes a row, so Phase 1's model rows have a parent ──
INSERT INTO providers (name, adapter_type, enabled) VALUES
    ('openai',    'openai',    true),
    ('anthropic', 'anthropic', true),
    ('ollama',    'ollama',    true);

-- Defensive: any model row referencing a provider name beyond the three (Phase 1 validation made
-- this impossible, but a migration must not assume) gets a DISABLED placeholder row rather than a
-- failed migration — the binding is preserved and the operator sees the row to fix.
INSERT INTO providers (name, adapter_type, enabled)
SELECT DISTINCT m.provider_name, 'openai_compatible', false
FROM models m
WHERE m.provider_name NOT IN (SELECT name FROM providers);

-- ── The migration that matters: models.provider_name (Phase 1 string) → models.provider_id FK ──
-- Live registry data: every existing model row must re-point to the provider row carrying the SAME
-- name it was bound to — proven by ProvidersMigrationBindingTest (V6-era rows keep their bindings).
ALTER TABLE models ADD COLUMN provider_id UUID;

UPDATE models m
SET    provider_id = p.id
FROM   providers p
WHERE  p.name = m.provider_name;

ALTER TABLE models ALTER COLUMN provider_id SET NOT NULL;

-- RESTRICT: a provider with live models is undeletable — a model can never silently lose its parent.
ALTER TABLE models
    ADD CONSTRAINT fk_models_provider FOREIGN KEY (provider_id)
    REFERENCES providers (id) ON DELETE RESTRICT;

-- The V6 uniqueness semantics carry over: one model id per provider.
ALTER TABLE models ADD CONSTRAINT uq_models_provider_model UNIQUE (provider_id, model_id);

-- Dropping the column drops the V6 UNIQUE(provider_name, model_id) with it. The name now lives
-- solely on providers.name; the registry reload joins.
ALTER TABLE models DROP COLUMN provider_name;
