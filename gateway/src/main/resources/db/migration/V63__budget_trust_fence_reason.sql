-- ============================================================================
-- V63 - why a budget tag is not trusted (Step 3, B2).
--
-- A FENCED or RECOVERING tag refuses budgeted traffic until attested; the operator deciding how to attest it needs to
-- know why it stopped: a lost counter store (epoch_missing, run_id, ...), a PRESERVED adjustment, an operator fence
-- (operator), a declared restore (declared_restore) or a recovery-boundary hold at first sight (recovery_boundary).
-- Written with every fence; cleared when an attestation makes the tag TRUSTED again. Nullable: rows fenced before this
-- migration simply have no recorded reason.
-- ============================================================================

ALTER TABLE budget_trust ADD COLUMN fence_reason TEXT;

COMMENT ON COLUMN budget_trust.fence_reason IS
    'Why the tag is FENCED or RECOVERING (the fence reason wire name); null while TRUSTED or for pre-V63 fences';
