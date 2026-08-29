-- Arc G phase 4b: which OUTBOUND KEY paid for this request.
--
-- WHY THIS IS THE PIECE THAT MAKES THE ARC REAL. Cost attribution across accounts is the stated
-- reason pools exist. Two keys on two accounts return identical completions, route to the same
-- model, and are indistinguishable in every column this table already has - so without this one,
-- "attribute spend per account" is a sentence rather than a capability.
--
-- THE NAME IS provider_credential_id, NOT credential_id. "credential" already means the INBOUND
-- virtual key in this schema (V26 credential_scope, V31 count_by credential,
-- Derivation.credentialScopeId), and usage_events is exactly the table where the two would be
-- confused: it already carries api_key_id, which IS the inbound side. Two different secrets, one
-- row, so the names have to stay apart.
--
-- NULLABLE, so every existing row stays valid with no backfill - and that makes NULL a clean
-- DISCRIMINATOR rather than merely a gap: a null row is one written before pools could be
-- attributed, or one served by a provider that expresses no addressable credential at all (the
-- three code-backed vendors, whose key is a Spring AI property rather than a row). That reading
-- only holds if pool traffic ALWAYS fills it, which is why the write is on the serving path rather
-- than best-effort.
--
-- NOT A FOREIGN KEY, deliberately, and for the same reason the identity chain above it is stored
-- chain-denormalised: this is an append-only high-volume ledger, and a historical row must keep
-- naming the key that paid even after that key is deleted. An FK with ON DELETE SET NULL would
-- rewrite history to say "nobody paid"; RESTRICT would make deleting a retired key impossible.
ALTER TABLE usage_events ADD COLUMN provider_credential_id UUID;

-- Attribution is a GROUP BY over a window, which is the same access shape the per-scope rollups
-- already use.
CREATE INDEX idx_usage_events_provider_credential_created
    ON usage_events (provider_credential_id, created_at)
    WHERE provider_credential_id IS NOT NULL;

COMMENT ON COLUMN usage_events.provider_credential_id IS
    'Arc G: the OUTBOUND pool member that served this request (provider_credentials.id, or the '
    'providers row id for a primary). NULL = pre-migration, or a provider expressing no '
    'addressable credential. Distinct from api_key_id, which is the INBOUND virtual key.';
