-- Quality-guarded routing, review-07 repair (2026-10-02). ADDITIVE ONLY: every new column is nullable, nothing is
-- back-filled, and no existing row gains a stronger guarantee than it had. With pointsman.quality.enabled=false
-- nothing writes here.

-- R4: the registry identity each evaluated model@version had at registration, captured by the server BEFORE any
-- evaluation (canonical JSON object). NULL = an epoch registered before this migration: it keeps its recorded verdict
-- and never promotes.
ALTER TABLE quality_epochs ADD COLUMN evaluated_identity TEXT;

-- R5: what was ACTUALLY served for an audit selection, captured at serve time: the registry digest of the serving row
-- and the evaluation-pipeline digest of the profile that served it. NULL = a selection recorded before this migration:
-- an audit window containing one cannot be sealed.
ALTER TABLE quality_audit_jobs ADD COLUMN served_registry_digest TEXT;
ALTER TABLE quality_audit_jobs ADD COLUMN serving_pipeline TEXT;

-- R2: an observed auxiliary cost above its admitted bound FENCES the account: the overrun is recorded as spent (never
-- discarded) and no further attempt is admitted until an operator clears the fence.
ALTER TABLE quality_aux_accounts ADD COLUMN fenced_at TIMESTAMPTZ;
ALTER TABLE quality_aux_accounts ADD COLUMN fence_reason TEXT;
