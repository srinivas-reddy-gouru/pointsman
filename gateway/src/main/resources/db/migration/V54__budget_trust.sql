-- budget_trust and budget_counter_init: the durable half of the budget fence (budget recovery design,
-- docs/project/design/budget-recovery.md, section 4.1, phase 1).
--
-- Why: a Redis counter that is missing used to read as unspent (limit_rule_reserve.lua set held = 0), so a Redis
-- loss re-granted every budget. Trust is now explicit: each hash tag has an epoch in Redis, checked inside every
-- reserve and settlement script, and a durable row here saying which generation is trusted.
--
-- budget_trust, one row per hash tag (a tenant-level scope node id, or 'platform'):
--   generation       the trusted generation; the Redis epoch must carry the same one.
--   state            UNINITIALIZED | TRUSTED | FENCED | RECOVERING.
--   redis_run_id     the Redis process run_id when trust was established (informational: the script compares the
--                    epoch's copy with the live INFO value).
--   max_durable_seq  the highest epoch seq durably recorded; 0 until durable reservations exist (phase 2).
--   recovery_id      the recovery or attestation that established this generation, when one did.
--   trusted_at       when this generation became trusted.
--   epoch_installed_at when the Redis epoch for this generation was written; NULL = never written, so a missing
--                    epoch is not yet installed rather than lost.
--
-- budget_counter_init, one row per counter per generation that did not start at zero:
--   basis            INSTALL (adopted at first installation) | NEW_PERIOD | ATTESTED | RECOVERED.
--   initial_micros   the balance the counter starts from in that generation; never negative.
CREATE TABLE budget_trust (
    tag              TEXT         PRIMARY KEY,
    generation       BIGINT       NOT NULL,
    state            TEXT         NOT NULL,
    redis_run_id     TEXT,
    max_durable_seq  BIGINT       NOT NULL DEFAULT 0,
    recovery_id      UUID,
    trusted_at       TIMESTAMPTZ,
    epoch_installed_at TIMESTAMPTZ,
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT budget_trust_state_check
        CHECK (state IN ('UNINITIALIZED', 'TRUSTED', 'FENCED', 'RECOVERING')),
    CONSTRAINT budget_trust_generation_positive CHECK (generation > 0),
    CONSTRAINT budget_trust_trusted_has_time CHECK (state <> 'TRUSTED' OR trusted_at IS NOT NULL)
);

CREATE TABLE budget_counter_init (
    counter_key      TEXT         NOT NULL,
    generation       BIGINT       NOT NULL,
    tag              TEXT         NOT NULL,
    bucket_id        TEXT         NOT NULL,
    recovery_id      UUID,
    initial_micros   BIGINT       NOT NULL,
    basis            TEXT         NOT NULL,
    evidence_ref     TEXT,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    PRIMARY KEY (counter_key, generation),
    CONSTRAINT budget_counter_init_non_negative CHECK (initial_micros >= 0),
    CONSTRAINT budget_counter_init_basis_check
        CHECK (basis IN ('INSTALL', 'NEW_PERIOD', 'ATTESTED', 'RECOVERED')),
    CONSTRAINT budget_counter_init_attested_has_evidence CHECK (basis <> 'ATTESTED' OR evidence_ref IS NOT NULL)
);

CREATE INDEX idx_budget_counter_init_tag_generation ON budget_counter_init (tag, generation);
CREATE INDEX idx_budget_counter_init_created_at     ON budget_counter_init (created_at);

-- One row: the deployment-wide first installation that adopted pre-fence counters (generation 1).
CREATE TABLE budget_fence_install (
    id               SMALLINT     PRIMARY KEY DEFAULT 1,
    installed_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    redis_run_id     TEXT         NOT NULL,
    tags_adopted     INTEGER      NOT NULL,
    counters_adopted INTEGER      NOT NULL,
    CONSTRAINT budget_fence_install_singleton CHECK (id = 1)
);

COMMENT ON TABLE budget_trust IS
    'Per hash tag: the trusted budget generation; the Redis epoch must match it or budgeted admission refuses';
COMMENT ON TABLE budget_counter_init IS
    'Explicit starting balances per counter per generation; a missing Redis counter is never read as zero';
COMMENT ON TABLE budget_fence_install IS
    'The one-time installation that adopted pre-fence counters as generation 1';
