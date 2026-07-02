-- admin_audit_events — the control-plane audit trail: who did what to which target, when. One row per
-- committed admin mutation (identity CRUD, key lifecycle, account management), written in the SAME
-- transaction as the mutation itself — a rollback leaves no audit row, a commit always leaves one.
--
-- Column types are reconciled against the AdminAuditEvent entity (timestamptz via
-- preferred_instant_jdbc_type, jsonb via SqlTypes.JSON) so ddl-auto: validate keeps booting.
CREATE TABLE admin_audit_events (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    occurred_at TIMESTAMPTZ NOT NULL,
    actor       TEXT NOT NULL,                    -- authenticated admin username ("system" if none)
    action      TEXT NOT NULL,                    -- e.g. key.issue / org.suspend / account.update
    target_type TEXT NOT NULL,                    -- ORGANIZATION | APP | USER | API_KEY | ADMIN_ACCOUNT
    target_id   TEXT,                             -- the target's id (uuid as text; null for bulk ops)
    detail      JSONB                             -- action-specific context (name, label, new limits…)
);

-- The two read paths: "what happened recently" and "everything that touched target X".
CREATE INDEX idx_admin_audit_occurred ON admin_audit_events (occurred_at);
CREATE INDEX idx_admin_audit_target   ON admin_audit_events (target_type, target_id);
