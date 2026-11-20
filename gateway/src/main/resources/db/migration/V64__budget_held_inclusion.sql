-- ============================================================================
-- V64 - which held settlement records an attestation included (Step 3, B3/B4).
--
-- A journal record is HELD when a restored database lost its settlement rows: it is the only evidence of that spend,
-- so the per-counter evidence report adds it to the counter's floor. Once an attestation's balance for a counter
-- includes it, it must stop counting there - and only then may the operator archive it. Generation numbers cannot say
-- this: a restore can roll a tag back to an older generation, so a later attestation can reissue a number a held record
-- already carries. This table records the inclusion itself, per (record, counter), in the attestation's transaction.
-- A restore that loses the attestation loses its inclusions with it, and the record counts again: never an under-count.
-- ============================================================================

CREATE TABLE budget_held_inclusion (
    event_id     UUID         NOT NULL,
    counter_key  TEXT         NOT NULL,
    recovery_id  UUID         NOT NULL,
    tag          TEXT         NOT NULL,
    generation   BIGINT       NOT NULL,
    cost_micros  BIGINT       NOT NULL,
    sha256       TEXT         NOT NULL,
    included_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),

    PRIMARY KEY (event_id, counter_key, recovery_id),
    CONSTRAINT budget_held_inclusion_cost_non_negative CHECK (cost_micros >= 0)
);

CREATE INDEX idx_budget_held_inclusion_tag ON budget_held_inclusion (tag);

COMMENT ON TABLE budget_held_inclusion IS
    'Held journal settlements an attestation''s balance included, per counter: excluded from that counter''s evidence '
    'floor afterwards, and the condition for archiving the record';
