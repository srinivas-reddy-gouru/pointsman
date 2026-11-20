-- Arc G phase 4a: a per-member outbound TPM ceiling.
--
-- WHY ON THE ROW AND NOT IN routing.provider-limits. That config key is a PROVIDER TOTAL - one
-- ceiling for everything the gateway sends to a vendor - and phase 3 refused to read it per member
-- for exactly this reason: per-key limits are INDEPENDENT rather than a division of one total.
-- Reading the provider tally per member would cool every member the moment the provider neared its
-- aggregate ceiling, which is the false coupling pools exist to remove. Two keys bought on two
-- accounts have two ceilings and neither one is half of anything.
--
-- A NUMBER, NOT A VOCABULARY. One nullable BIGINT and nothing else: no window, no condition, no
-- per-model breakdown. A second limits language growing here alongside the rules engine is the real
-- risk in this slice, and the boundary is deliberate - the moment a limit wants a condition or a
-- window it is a RULE, and rules belong to the rules engine, which already has a vocabulary, an
-- evaluator and an audit trail. This column exists to answer one question at selection time
-- ("can this key absorb the request") and nothing more.
--
-- NULL MEANS NO DECLARED CEILING, which is infinite headroom rather than zero - the same ruling
-- ProviderHealthRegistry.tpmHeadroom already makes for a provider with no configured limit, and
-- the same one isAvailable has always made. Zero would exclude every member in every deployment
-- that declares nothing, which is the default configuration.
ALTER TABLE provider_credentials ADD COLUMN tpm_limit BIGINT;

-- The PRIMARY's ceiling, on the providers row, because the primary's credential_ref is there too.
-- Phase 1 composed the pool as primary-from-providers plus siblings-from-here rather than
-- backfilling the primary into this table, so its limit has to follow its ref or the pool becomes
-- asymmetric in a way an operator cannot see: a primary that can never declare a limit is a member
-- that is always selectable, silently absorbing everything its siblings refuse.
ALTER TABLE providers ADD COLUMN credential_tpm_limit BIGINT;

COMMENT ON COLUMN provider_credentials.tpm_limit IS
    'Arc G: this KEY''s outbound tokens-per-minute ceiling. NULL = none declared = infinite '
    'headroom. Independent of routing.provider-limits, which is a provider TOTAL.';
COMMENT ON COLUMN providers.credential_tpm_limit IS
    'Arc G: the ceiling for the PRIMARY credential (the one on credential_ref). The sibling '
    'equivalent is provider_credentials.tpm_limit; the registry composes both into one pool.';
