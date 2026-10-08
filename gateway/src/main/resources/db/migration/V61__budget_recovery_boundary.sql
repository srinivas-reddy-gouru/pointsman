-- ============================================================================
-- V61 - budget recovery boundary (batch 45, P1 / D-R4).
--
-- A tag with NO budget_trust row used to start as generation 1 TRUSTED with its counters at zero. That is right on an
-- intact database (the row is written at the tag's first budgeted reservation) and a regrant after PostgreSQL is
-- restored from a backup older than that first reservation while the counter Redis is lost: the post-backup spend
-- exists nowhere the gateway can read. A boundary row marks such an event durably, in the restored database itself.
-- While a boundary is OPEN, a tag first seen without a trust row whose scope was created before boundary_at (or
-- whose creation cannot be established) starts RECOVERING - refused before dispatch until attested - instead of
-- TRUSTED. Tenants created after the boundary start as before.
--
-- source DECLARED_RESTORE: recorded at startup from pointsman.budget.recovery.restore-id (the restore procedure).
-- source COUNTER_STORE_LOSS: recorded when a previously ACTIVE tag's epoch is found missing (a safety net; it cannot
-- see a loss on a deployment with no active epochs). Closing a boundary never reopens a held tag.
-- ============================================================================

CREATE TABLE budget_recovery_boundary (
    id             UUID         PRIMARY KEY,
    source         TEXT         NOT NULL,
    source_ref     TEXT         NOT NULL,
    boundary_at    TIMESTAMPTZ  NOT NULL,
    recorded_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    closed_at      TIMESTAMPTZ,
    closed_by      TEXT,
    closed_reason  TEXT,

    CONSTRAINT budget_recovery_boundary_source_check CHECK (source IN ('DECLARED_RESTORE', 'COUNTER_STORE_LOSS')),
    CONSTRAINT budget_recovery_boundary_once UNIQUE (source, source_ref),
    CONSTRAINT budget_recovery_boundary_closed_has_reason
        CHECK (closed_at IS NULL OR (closed_by IS NOT NULL AND closed_reason IS NOT NULL))
);

CREATE INDEX idx_budget_recovery_boundary_open ON budget_recovery_boundary (boundary_at) WHERE closed_at IS NULL;

COMMENT ON TABLE budget_recovery_boundary IS
    'Durable restore / counter-loss boundaries: a tag first seen with no trust row whose scope predates an open '
    'boundary starts RECOVERING (attest to reopen), never TRUSTED at zero';
