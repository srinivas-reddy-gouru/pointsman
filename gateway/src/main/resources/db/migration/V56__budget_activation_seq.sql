-- The activation claim's fencing token (review of 08a20a75, budget recovery design "Phase 1 correction: epoch
-- activation protocol").
--
-- Why: an activator can claim, pause before writing Redis, lose its lease, and resume after a successor has claimed,
-- written its inactive epoch and recorded ACTIVE. The activation id alone could not stop the stale activator from
-- overwriting the successor's epoch, whose completion would then read as a loss. activation_seq increases with every
-- claim of a tag, under the same compare-and-set that makes the claim; the Redis epoch records it, and the activation
-- script refuses a claim older than the epoch's.
ALTER TABLE budget_trust ADD COLUMN activation_seq BIGINT NOT NULL DEFAULT 0;

COMMENT ON COLUMN budget_trust.activation_seq IS
    'Fencing token: increases with every activation claim; the Redis epoch refuses writes from an older claim';
