-- provider_credentials - Arc G phase 1: more than one outbound key per provider.
--
-- WHY THIS EXISTS. Rate limits are per-key at every vendor, so anyone running real volume holds
-- two or more keys and expects the gateway to use them. A 429 is global truth about ONE ACCOUNT'S
-- KEY, not about the vendor - which is why the cooldown, today keyed by deployment, has to learn
-- to key by credential (Arc G phase 3). This table is the storage half.
--
-- WHAT A CREDENTIAL IS NOT: an arm. Two keys serve the same model, so any quality difference
-- between them is noise, and the bandit's exploration floor is a global epsilon DIVIDED among
-- candidates - duplicating a provider would cut every real arm's exploration share to explore
-- between rows that are identical by construction. Credentials sit UNDERNEATH the arm, with the
-- same posture the reward already takes: RateLimited and ProviderBillingExhausted are exempt from
-- penalizesArm because they are capacity, not quality. A key's limit is the same class of fact.
--
-- NAMING. "credential" already means the INBOUND virtual key in this schema (V26 credential_scope,
-- V31 count_by credential, Derivation.credentialScopeId). These are OUTBOUND. Everything here says
-- provider_credential, never bare credential, so the two vocabularies stay distinguishable.
--
-- SIBLINGS ONLY, DELIBERATELY. The PRIMARY credential stays on providers.credential_ref, which is
-- what the admin door, the config import round-trip and the seed file all write today. This table
-- holds the SECOND key onward. The registry composes the two into one symmetric list at load, so
-- every reader downstream sees a pool and a provider with no rows here composes exactly the pool
-- it has today - byte-identical, by construction rather than by backfill. Moving the primary into
-- this table means moving the write surface and the export round-trip with it, which is a later
-- phase and its own slice.
CREATE TABLE provider_credentials (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),

    -- CASCADE, unlike models' RESTRICT: a model losing its provider silently is a routing defect,
    -- but a sibling key outliving the provider it belongs to is orphaned config that can never be
    -- selected. Deleting a provider is already refused while it has live models (admin service).
    provider_id    UUID NOT NULL REFERENCES providers (id) ON DELETE CASCADE,

    -- Operator-facing name, unique within the provider. This is what an operator reads in a log
    -- line; the stable ID above is what the ledger and metrics correlate on, because a label can
    -- be renamed and historical rows must not lose their referent.
    label          TEXT NOT NULL,

    -- env:NAME. A REFERENCE, never a secret - the same contract and the same resolution chain as
    -- providers.credential_ref, and validated by the same regex. Pools must not weaken that.
    credential_ref TEXT NOT NULL,

    enabled        BOOLEAN NOT NULL DEFAULT true,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT uq_provider_credentials_label UNIQUE (provider_id, label)
);

-- The pool is composed per provider on every registry reload.
CREATE INDEX idx_provider_credentials_provider ON provider_credentials (provider_id);

-- No backfill. An empty table is the correct initial state: every provider's sole credential is
-- already on its own row, and inserting a duplicate of it here would create the second truth this
-- shape exists to avoid.
COMMENT ON TABLE provider_credentials IS
    'Arc G: additional OUTBOUND provider keys beyond providers.credential_ref. Siblings only - the '
    'registry composes primary + siblings into one pool at load. Never holds a secret.';
