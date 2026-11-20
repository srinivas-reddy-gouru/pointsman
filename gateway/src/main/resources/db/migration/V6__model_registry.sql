-- models — the dynamic model registry's control-plane source of truth (design §2, Phase 1 subset):
-- model ids, aliases, pricing, context limits, capabilities, fallbacks, and routing patterns become
-- DATA, mutated by admin calls and propagated to every instance's in-memory snapshot with zero
-- restart. Phase 1 keeps providers as code beans: provider_name is a plain string matched against a
-- registered code provider's name() at write time (the providers table is Phase 2).
--
-- The request hot path NEVER reads these tables — it reads only the in-memory RegistrySnapshot
-- (the plane-separation invariant, enforced by an architecture test). Column types are reconciled
-- against the RegistryModel entity so ddl-auto: validate keeps booting.
CREATE TABLE models (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    provider_name    TEXT NOT NULL,               -- must match a registered code provider's name()
    model_id         TEXT NOT NULL,               -- canonical id, e.g. gpt-4o-mini
    aliases          TEXT[],                      -- alias → this model (e.g. gpt-4o-mini-latest)
    input_per_1k     NUMERIC(12,6),               -- USD per 1k prompt tokens (null = unpriced)
    output_per_1k    NUMERIC(12,6),               -- USD per 1k completion tokens
    context_window   INT,                         -- max input context (tokens)
    max_output       INT,                         -- max completion tokens
    capabilities     JSONB NOT NULL DEFAULT '{}', -- e.g. {"vision": true, "tools": false}
    fallback_model   TEXT,                        -- model_id to substitute on provider failure
    routing_patterns TEXT[],                      -- regexes routed to this model (replaces yaml rules)
    enabled          BOOLEAN NOT NULL DEFAULT false,
    deprecated_at    TIMESTAMPTZ,                 -- soft signal; serving continues until disabled
    tags             TEXT[],
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (provider_name, model_id)
);

CREATE INDEX idx_models_enabled ON models (enabled);

-- registry_version — a single-row counter bumped in the SAME transaction as any models mutation.
-- Snapshots carry the version they were built from; the gateway.registry.version gauge makes
-- cross-instance convergence a dashboard fact instead of a guess.
CREATE TABLE registry_version (
    id      INT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    version BIGINT NOT NULL DEFAULT 0
);

INSERT INTO registry_version (id, version) VALUES (1, 0);
