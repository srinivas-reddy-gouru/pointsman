-- Budget epoch activation (budget recovery design, "Phase 1 correction: epoch activation protocol").
--
-- Why: phase 1 used one marker, epoch_installed_at, for two different facts - "never activated" and "activation may
-- already have admitted traffic". The two-replica soak on 15 September fenced a tag whose epoch another replica had
-- just installed, and review found the reverse window: an epoch written before its durable acknowledgement could
-- admit spend that a later re-initialization would lose. Activation is now a durable state machine per tag and
-- generation, and the Redis epoch admits traffic only once PostgreSQL says ACTIVE.
--
-- activation_state       NONE (never claimed) | ACTIVATING (claimed; the epoch, if written, admits nothing) |
--                        ACTIVE (durably acknowledged; a missing epoch is a loss).
-- activation_id          the claim that owns the ACTIVATING or ACTIVE state; the Redis epoch carries the same id.
-- activation_started_at  when the claim was made; an ACTIVATING claim older than the lease may be taken over.
ALTER TABLE budget_trust ADD COLUMN activation_state      TEXT NOT NULL DEFAULT 'NONE';
ALTER TABLE budget_trust ADD COLUMN activation_id         UUID;
ALTER TABLE budget_trust ADD COLUMN activation_started_at TIMESTAMPTZ;

-- Existing rows: an installed epoch was admitting traffic, so it is ACTIVE with no activation id (the epoch it wrote
-- predates the id; completing it is allowed only for that legacy shape). An uninstalled one was never activated.
UPDATE budget_trust SET activation_state = 'ACTIVE', activation_started_at = epoch_installed_at
 WHERE epoch_installed_at IS NOT NULL;

ALTER TABLE budget_trust DROP COLUMN epoch_installed_at;

ALTER TABLE budget_trust ADD CONSTRAINT budget_trust_activation_state_check
    CHECK (activation_state IN ('NONE', 'ACTIVATING', 'ACTIVE'));
ALTER TABLE budget_trust ADD CONSTRAINT budget_trust_activating_is_claimed
    CHECK (activation_state <> 'ACTIVATING' OR (activation_id IS NOT NULL AND activation_started_at IS NOT NULL));

COMMENT ON COLUMN budget_trust.activation_state IS
    'NONE | ACTIVATING (the epoch admits nothing) | ACTIVE (durably acknowledged; a missing epoch is a loss)';
